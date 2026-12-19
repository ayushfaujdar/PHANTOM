/** @type {import('tailwindcss').Config} */
export default {
  content: ['./index.html', './src/**/*.{ts,tsx}'],
  theme: {
    extend: {
      colors: {
        phantom: {
          bg: '#0a0a0c',
          surface: '#141419',
          card: '#1c1c22',
          border: '#2a2a33',
          text: '#f2f2f5',
          muted: '#b9b9c4',
          accent: '#8b7cff',
          ok: '#34d399',
          warn: '#fbbf24',
          danger: '#ff6b6b',
        },
      },
    },
  },
  plugins: [],
};
