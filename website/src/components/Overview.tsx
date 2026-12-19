import type { DeviceInfoResponse, StatusResponse } from '@shared/api-contracts/api-v1';
import { Card, StatRow, UsageBar } from './Card';
import { chargingSourceLabel, formatBytes, formatDuration } from '../format';

/**
 * Overview dashboard: server status, device identity, battery, storage.
 * Every value comes from the live API; when Android cannot report a
 * value, the UI says so instead of guessing.
 */
export function Overview({
  status,
  device,
}: {
  status: StatusResponse;
  device: DeviceInfoResponse;
}) {
  const battery = device.battery;
  const batteryText =
    battery.percent < 0
      ? 'Not reported'
      : battery.charging
        ? `${battery.percent}% · Charging (${chargingSourceLabel(battery.chargingSource)})`
        : `${battery.percent}% · ${chargingSourceLabel(battery.chargingSource)}`;

  const internal = device.internalStorage;
  const internalUsed = Math.max(0, internal.totalBytes - internal.availableBytes);
  const external = device.externalStorage;

  return (
    <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
      <Card title="Server">
        <StatRow label="Status" value="Online" />
        <StatRow label="Version" value={status.version} />
        <StatRow label="Server uptime" value={formatDuration(status.serverUptimeMillis)} />
        <StatRow label="Device uptime" value={formatDuration(status.deviceUptimeMillis)} />
      </Card>

      <Card title="Device">
        <StatRow label="Model" value={device.model} />
        <StatRow label="Manufacturer" value={device.manufacturer} />
        <StatRow label="Android" value={`${device.androidVersion} (API ${device.sdkInt})`} />
        <StatRow label="Device" value={device.device} />
      </Card>

      <Card title="Battery">
        <StatRow label="Charge" value={batteryText} />
        {battery.percent >= 0 && (
          <>
            <div className="mt-4">
              <UsageBar
                usedBytes={battery.percent}
                totalBytes={100}
                label="Charge level"
                suffix="charged"
              />
            </div>
            <p className="mt-3 text-xs text-phantom-muted">
              {battery.charging
                ? `Charging via ${chargingSourceLabel(battery.chargingSource).toLowerCase()}.`
                : 'Not charging.'}
            </p>
          </>
        )}
      </Card>

      <Card title="Storage">
        <UsageBar
          usedBytes={internalUsed}
          totalBytes={internal.totalBytes}
          label={internal.label}
        />
        <p className="mt-2 text-xs text-phantom-muted">
          {formatBytes(internal.availableBytes)} free of {formatBytes(internal.totalBytes)}
        </p>
        {external ? (
          <div className="mt-5">
            <UsageBar
              usedBytes={Math.max(0, external.totalBytes - external.availableBytes)}
              totalBytes={external.totalBytes}
              label={external.label}
            />
            <p className="mt-2 text-xs text-phantom-muted">
              {formatBytes(external.availableBytes)} free of {formatBytes(external.totalBytes)}
            </p>
          </div>
        ) : (
          <p className="mt-4 text-xs text-phantom-muted">
            Shared storage totals are not reported by this device.
          </p>
        )}
      </Card>
    </div>
  );
}
