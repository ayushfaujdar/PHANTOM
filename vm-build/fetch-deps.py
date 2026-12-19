#!/usr/bin/env python3
"""Fetch Maven dependencies with curl into the shared local repo.

Why this exists: in this VM, Gradle's own HTTP client cannot fetch from
Maven Central / Google Maven through the egress proxy (its requests get
connection-reset), while curl and plain Java can. So this script resolves
the transitive dependency closure itself (POM parsing) and downloads every
artifact with curl into ~/maven-local-repo, after which the Gradle build
runs --offline against that repo (see vm-build/settings.gradle.kts.localrepo).

Usage:
  python3 fetch-deps.py [--repo DIR] [--roots FILE]
Defaults: repo ~/maven-local-repo, roots vm-build/roots.txt (next to script).

The script only ADDS files; it never overwrites an artifact already present
in the local repo, so re-runs are safe and incremental.
"""
import argparse
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from collections import deque

REPOS = [
    ("central", "https://repo.maven.apache.org/maven2"),
    ("google", "https://dl.google.com/dl/android/maven2"),
]

SKIP_SCOPES = {"test", "provided", "system"}
# Artifacts whose POMs are known to be absent/broken or unneeded for Gradle.
SKIP_ARTIFACTS = set()


def local(tag):
    return tag.rsplit("}", 1)[-1]


def children(elem, name):
    return [c for c in elem if local(c.tag) == name]


def child(elem, name):
    for c in elem:
        if local(c.tag) == name:
            return c
    return None


def text(elem, name, default=None):
    c = child(elem, name) if elem is not None else None
    if c is not None and c.text:
        return c.text.strip()
    return default


class Pom:
    def __init__(self, coord, xml_path):
        self.coord = coord  # (group, artifact, version)
        self.group, self.artifact, self.version = coord
        self.tree = ET.parse(xml_path)
        self.root = self.tree.getroot()
        self.properties = {}
        self.dep_mgmt = {}  # (g,a) -> version
        self.mgmt_imports = []  # [(g, a, version-spec)] BOM imports (scope=import)
        self.dependencies = []  # dicts
        self.packaging = "jar"
        self.parent = None
        self._parse()

    def _parse(self):
        props = child(self.root, "properties")
        if props is not None:
            for p in props:
                if p.text:
                    self.properties[local(p.tag)] = p.text.strip()
        self.packaging = text(self.root, "packaging", "jar") or "jar"
        parent = child(self.root, "parent")
        if parent is not None:
            pg = text(parent, "groupId")
            pa = text(parent, "artifactId")
            pv = text(parent, "version")
            if pg and pa and pv:
                self.parent = (pg, pa, pv)
        mgmt = child(self.root, "dependencyManagement")
        if mgmt is not None:
            deps = child(mgmt, "dependencies")
            if deps is not None:
                for d in children(deps, "dependency"):
                    g = text(d, "groupId")
                    a = text(d, "artifactId")
                    v = text(d, "version")
                    scope = text(d, "scope", "compile") or "compile"
                    if scope == "import" and g and a and v:
                        self.mgmt_imports.append((g, a, v))
                    if g and a and v:
                        self.dep_mgmt[(g, a)] = v
        deps = child(self.root, "dependencies")
        if deps is not None:
            for d in children(deps, "dependency"):
                g = text(d, "groupId")
                a = text(d, "artifactId")
                v = text(d, "version")
                scope = text(d, "scope", "compile") or "compile"
                typ = text(d, "type", "jar") or "jar"
                optional = (text(d, "optional", "false") or "false").lower() == "true"
                excl = set()
                excls = child(d, "exclusions")
                if excls is not None:
                    for e in children(excls, "exclusion"):
                        eg = text(e, "groupId")
                        ea = text(e, "artifactId")
                        if eg and ea:
                            excl.add((eg, ea))
                if g and a:
                    self.dependencies.append(
                        dict(group=g, artifact=a, version=v, scope=scope,
                             type=typ, optional=optional, exclusions=excl)
                    )


class Resolver:
    def __init__(self, repo_dir):
        self.repo_dir = repo_dir
        self.cache_dir = os.path.join(repo_dir, ".fetch-cache")
        os.makedirs(self.cache_dir, exist_ok=True)
        self.poms = {}  # coord -> Pom
        # {(g, a, v)} — EVERY version referenced anywhere is fetched.
        # (An earlier version of this script keyed by (g, a) with
        # first-wins, which dropped symbol-processing-api:2.0.21-1.0.25
        # because Room's POM references 1.9.0-1.0.13 first; Gradle needs
        # both — it resolves version conflicts per-configuration itself,
        # so the local repo must carry all of them.)
        self.resolved = set()
        self.downloaded = []
        self.failed = []

    # ---- fetching ----
    def _url_for(self, coord, filename):
        g, a, v = coord
        path = f"{g.replace('.', '/')}/{a}/{v}/{filename}"
        return [(name, f"{base}/{path}") for name, base in REPOS]

    def fetch(self, coord, filename):
        """Download a file, trying each repo. Returns local path or None."""
        dest = os.path.join(
            self.cache_dir,
            coord[0].replace(".", "/"), coord[1], coord[2], filename,
        )
        if os.path.exists(dest) and os.path.getsize(dest) > 0:
            return dest
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        for name, url in self._url_for(coord, filename):
            tmp = dest + ".tmp"
            r = subprocess.run(
                ["curl", "-sS", "-L", "--retry", "2", "--max-time", "60",
                 "-o", tmp, "-w", "%{http_code}", url],
                capture_output=True, text=True,
            )
            code = r.stdout.strip()
            if r.returncode == 0 and code == "200" and os.path.exists(tmp) \
                    and os.path.getsize(tmp) > 0:
                os.replace(tmp, dest)
                return dest
            if os.path.exists(tmp):
                os.remove(tmp)
        return None

    def get_pom(self, coord):
        if coord in self.poms:
            return self.poms[coord]
        g, a, v = coord
        # Prefer the copy already in the local repo (avoids re-downloading
        # POMs for artifacts resolved in earlier runs, e.g. AGP/Kotlin).
        repo_pom = os.path.join(
            self.repo_dir, g.replace(".", "/"), a, v, f"{a}-{v}.pom")
        if os.path.exists(repo_pom) and os.path.getsize(repo_pom) > 0:
            path = repo_pom
        else:
            path = self.fetch(coord, f"{a}-{v}.pom")
            if path is None:
                return None
        pom = Pom(coord, path)
        self.poms[coord] = pom
        return pom

    # ---- property substitution ----
    def _substitute(self, s, props, coord):
        if not s:
            return s
        props = dict(props)
        props.setdefault("project.groupId", coord[0])
        props.setdefault("project.artifactId", coord[1])
        props.setdefault("project.version", coord[2])
        for _ in range(10):
            m = re.search(r"\$\{([^}]+)\}", s)
            if not m:
                break
            key = m.group(1)
            if key in props:
                s = s.replace(m.group(0), props[key])
            else:
                break
        return s

    def merged_props_and_mgmt(self, coord):
        """Walk the parent chain; return (properties, dep_mgmt, imports)
        with child entries overriding parent entries. `imports` collects
        the BOM imports (scope=import in dependencyManagement) from every
        POM in the chain."""
        chain = []
        seen = set()
        cur = coord
        while cur and cur not in seen:
            seen.add(cur)
            pom = self.get_pom(cur)
            if pom is None:
                break
            chain.append(pom)
            cur = pom.parent
        props, mgmt, imports = {}, {}, []
        for pom in reversed(chain):  # parent first, child overrides
            props.update(pom.properties)
            mgmt.update(pom.dep_mgmt)
            imports.extend(pom.mgmt_imports)
        return props, mgmt, imports

    def resolve_version(self, dep, props, mgmt, coord):
        v = dep["version"]
        if v:
            v = self._substitute(v, props, coord)
            if v and "${" not in v:
                return v
        key = (dep["group"], dep["artifact"])
        if key in mgmt:
            v = self._substitute(mgmt[key], props, coord)
            if v and "${" not in v:
                return v
        return None

    def resolve_range(self, coord, version_spec):
        """Pick the highest released version satisfying a Maven range."""
        spec = version_spec.strip()
        # Single-version range "[x]" means exactly version x (very common in
        # AndroidX POMs, e.g. room-runtime depends on room-migration [2.6.1]).
        m1 = re.match(r"^\[([^\]]+)\]$", spec)
        if m1:
            return m1.group(1).strip()
        m = re.match(r"^[\[(]([^,\]\)]+)?\s*,\s*([^,\]\)]+)?[\]\)]$",
                     spec)
        if not m:
            return None
        lo, hi = m.group(1), m.group(2)
        lo_inc = version_spec.strip().startswith("[")
        hi_inc = version_spec.strip().endswith("]")
        g, a, _ = coord
        meta = self.fetch((g, a, "metadata"), "maven-metadata.xml")
        if meta is None:
            # metadata lives at group/artifact/, not under a version dir
            path = os.path.join(self.cache_dir, g.replace(".", "/"), a,
                                "maven-metadata.xml")
            if not os.path.exists(path):
                for name, base in REPOS:
                    url = f"{base}/{g.replace('.', '/')}/{a}/maven-metadata.xml"
                    r = subprocess.run(
                        ["curl", "-sS", "-L", "--max-time", "30",
                         "-o", path + ".tmp", "-w", "%{http_code}", url],
                        capture_output=True, text=True)
                    if r.returncode == 0 and r.stdout.strip() == "200":
                        os.makedirs(os.path.dirname(path), exist_ok=True)
                        os.replace(path + ".tmp", path)
                        break
            meta = path if os.path.exists(path) else None
        if meta is None:
            return None
        try:
            root = ET.parse(meta).getroot()
        except ET.ParseError:
            return None
        versions = []
        for v in root.iter():
            if local(v.tag) == "version" and v.text:
                versions.append(v.text.strip())
        def keyfn(v):
            parts = []
            for p in re.split(r"[.\-]", v):
                parts.append((0, int(p), "") if p.isdigit() else (1, 0, p))
            return parts
        cands = []
        for v in versions:
            if lo and (keyfn(v) < keyfn(lo) or (keyfn(v) == keyfn(lo) and not lo_inc)):
                continue
            if hi and (keyfn(v) > keyfn(hi) or (keyfn(v) == keyfn(hi) and not hi_inc)):
                continue
            cands.append(v)
        if not cands:
            return None
        cands.sort(key=keyfn)
        return cands[-1]

    # ---- main resolution ----
    def resolve(self, roots):
        queue = deque()
        for coord in roots:
            queue.append((coord, set()))  # (coord, exclusions inherited)
        while queue:
            coord, inherited_excl = queue.popleft()
            g, a, v = coord
            if (g, a) in SKIP_ARTIFACTS:
                continue
            if coord in self.resolved:
                continue
            self.resolved.add(coord)
            pom = self.get_pom(coord)
            if pom is None:
                print(f"  !! POM not found: {g}:{a}:{v}")
                self.failed.append(f"{g}:{a}:{v} (pom)")
                continue
            props, mgmt, imports = self.merged_props_and_mgmt(coord)
            # BOM imports: Gradle resolves these when parsing the POM, so
            # the BOM POM must be present in the local repo too. Queue
            # each BOM for download and merge its dependencyManagement so
            # version-less dependencies below resolve.
            for (ig, ia, iv_spec) in imports:
                iv = self._substitute(iv_spec, props, coord)
                if not iv or "${" in iv:
                    continue
                icoord = (ig, ia, iv)
                queue.append((icoord, set()))
                if self.get_pom(icoord) is not None:
                    _, imgmt, _ = self.merged_props_and_mgmt(icoord)
                    for k, val in imgmt.items():
                        mgmt.setdefault(k, val)
            # Inherit parent dependencies too (walk the chain). Parent
            # POMs are also queued: Gradle needs them in the repo to
            # parse the child POM offline.
            all_deps = list(pom.dependencies)
            seen_parents = set()
            cur = pom.parent
            while cur and cur not in seen_parents:
                seen_parents.add(cur)
                ppom = self.get_pom(cur)
                if ppom is None:
                    break
                all_deps.extend(ppom.dependencies)
                queue.append((cur, set()))
                cur = ppom.parent
            for dep in all_deps:
                dg = self._substitute(dep["group"], props, coord)
                da = self._substitute(dep["artifact"], props, coord)
                if (dg, da) in inherited_excl or (dg, "*") in inherited_excl \
                        or ("*", da) in inherited_excl:
                    continue
                if dep["scope"] in SKIP_SCOPES or dep["optional"]:
                    continue
                if dep["scope"] == "import":
                    # BOM import: merge its dependencyManagement.
                    iv = self.resolve_version(dep, props, mgmt, coord)
                    if iv:
                        ipom = self.get_pom((dg, da, iv))
                        if ipom:
                            _, imgmt, _ = self.merged_props_and_mgmt((dg, da, iv))
                            for k, val in imgmt.items():
                                mgmt.setdefault(k, val)
                    continue
                dv = self.resolve_version(dep, props, mgmt, coord)
                if dv is None:
                    print(f"  !! no version for {dg}:{da} "
                          f"(needed by {g}:{a}:{v})")
                    self.failed.append(f"{dg}:{da} (version)")
                    continue
                if dv.startswith("[") or dv.startswith("("):
                    rv = self.resolve_range((dg, da, dv), dv)
                    if rv is None:
                        print(f"  !! cannot resolve range {dv} for {dg}:{da}")
                        self.failed.append(f"{dg}:{da} (range {dv})")
                        continue
                    dv = rv
                queue.append(((dg, da, dv),
                              inherited_excl | dep["exclusions"]))
        return self.resolved

    # ---- downloading ----
    def download_all(self):
        for (g, a, v) in sorted(self.resolved):
            coord = (g, a, v)
            pom = self.poms.get(coord)
            packaging = pom.packaging if pom else "jar"
            dest_dir = os.path.join(self.repo_dir, g.replace(".", "/"), a, v)
            os.makedirs(dest_dir, exist_ok=True)
            pom_dest = os.path.join(dest_dir, f"{a}-{v}.pom")
            if not os.path.exists(pom_dest):
                src = self.fetch(coord, f"{a}-{v}.pom")
                if src:
                    with open(src, "rb") as fsrc, open(pom_dest, "wb") as fdst:
                        fdst.write(fsrc.read())
            if packaging == "pom":
                continue
            ext = {"jar": "jar", "aar": "aar", "bundle": "jar"}.get(packaging)
            if ext is None:
                print(f"  !! unknown packaging {packaging} for {g}:{a}:{v}")
                self.failed.append(f"{g}:{a}:{v} (packaging {packaging})")
                continue
            art_dest = os.path.join(dest_dir, f"{a}-{v}.{ext}")
            if os.path.exists(art_dest) and os.path.getsize(art_dest) > 0:
                continue
            src = self.fetch(coord, f"{a}-{v}.{ext}")
            if src is None:
                print(f"  !! artifact not found: {g}:{a}:{v}.{ext}")
                self.failed.append(f"{g}:{a}:{v}.{ext}")
                continue
            with open(src, "rb") as fsrc:
                head = fsrc.read(4)
                if head[:2] != b"PK":
                    print(f"  !! bad artifact (not a zip): {g}:{a}:{v}.{ext}")
                    self.failed.append(f"{g}:{a}:{v}.{ext} (bad zip)")
                    continue
            with open(src, "rb") as fsrc, open(art_dest, "wb") as fdst:
                fdst.write(fsrc.read())
            self.downloaded.append(f"{g}:{a}:{v}.{ext}")
        return self.downloaded


def parse_coord(s):
    parts = s.strip().split(":")
    if len(parts) != 3:
        raise ValueError(f"bad coordinate: {s!r} (want group:artifact:version)")
    return tuple(p.strip() for p in parts)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--repo", default=os.path.expanduser("~/maven-local-repo"))
    ap.add_argument("--roots", default=None)
    args = ap.parse_args()
    here = os.path.dirname(os.path.abspath(__file__))
    roots_file = args.roots or os.path.join(here, "roots.txt")
    roots = []
    with open(roots_file) as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            roots.append(parse_coord(line))
    print(f"Resolving {len(roots)} root coordinates into {args.repo}")
    r = Resolver(args.repo)
    resolved = r.resolve(roots)
    print(f"Resolved {len(resolved)} artifacts")
    downloaded = r.download_all()
    print(f"Downloaded {len(downloaded)} new artifacts")
    if r.failed:
        print(f"FAILED ({len(r.failed)}):")
        for f in r.failed:
            print(f"  - {f}")
        return 1
    print("All artifacts present.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
