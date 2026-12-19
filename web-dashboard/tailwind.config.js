/** @type {import('tailwindcss').Config} */
export default {
  content: ["./index.html", "./src/**/*.{js,ts,jsx,tsx}"],
  theme: {
    extend: {
      colors: {
        canvas: "var(--cp-bg)",
        surface: "var(--cp-surface)",
        surfaceAlt: "var(--cp-surface-alt)",
        borderSubtle: "var(--cp-border)",
        ink: "var(--cp-text)",
        inkMuted: "var(--cp-text-muted)",
        brand: "var(--cp-brand)",
        brandText: "var(--cp-brand-text)"
      }
    }
  },
  plugins: []
};
