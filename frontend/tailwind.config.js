import defaultTheme from 'tailwindcss/defaultTheme';

// The owner's media palette (DESIGN.md): status colours and the five source colours. Tailwind's
// own families are remapped onto them, so `text-emerald-400`, `bg-red-500/10` and the like across
// the pages pick up the new look without a rewrite. Each scale is built from one anchor (the 400
// or 500 step) mixed toward white for lighter steps and toward the plane for darker ones.
function mix(a, b, t) {
	const h = (x) => [1, 3, 5].map((i) => parseInt(x.slice(i, i + 2), 16));
	const [p, q] = [h(a), h(b)];
	return '#' + p.map((v, i) => Math.round(v + (q[i] - v) * t).toString(16).padStart(2, '0')).join('');
}
function scale(c400, c500 = c400) {
	const W = '#ffffff', K = '#0d0d0d';
	return {
		50: mix(c400, W, 0.9), 100: mix(c400, W, 0.8), 200: mix(c400, W, 0.6), 300: mix(c400, W, 0.35),
		400: c400, 500: c500, 600: mix(c500, K, 0.15), 700: mix(c500, K, 0.32), 800: mix(c500, K, 0.5),
		900: mix(c500, K, 0.66), 950: mix(c500, K, 0.8),
	};
}
const good = scale('#4cc184', '#3aa872');
const crit = scale('#f0a080', '#d03b3b');
const warn = scale('#e8b53a', '#d9a12a');
const blue = scale('#5c9df0', '#3d86e6');
const sched = scale('#9a8ff4', '#7b6cf0');
const disc = scale('#ef8a5c', '#d95926');
const analyzer = scale('#e0a83a', '#c98500');

/** @type {import('tailwindcss').Config} */
export default {
	content: ['./src/**/*.{html,js,svelte,ts}'],
	darkMode: 'class',
	theme: {
		extend: {
			fontFamily: {
				sans: ['Barlow', ...defaultTheme.fontFamily.sans],
				// Numbers sit in the UI face with tabular figures (rule 10); `font-code` is the
				// monospace for log lines, paths and hashes only.
				mono: ['Barlow', ...defaultTheme.fontFamily.sans],
				code: defaultTheme.fontFamily.mono,
			},
			colors: {
				emerald: good, green: good, teal: good, lime: good,
				red: crit, rose: crit,
				amber: warn, yellow: warn,
				blue: blue, sky: blue, indigo: blue, cyan: blue,
				purple: sched, violet: sched, fuchsia: sched, pink: sched,
				orange: disc,
				src: {
					slsk: '#3987e5', lib: '#1f9d63', sched: '#7b6cf0', fm: '#d95926', an: '#c98500', sys: '#8d8b84',
				},
				surface: {
					primary: 'var(--bg-primary)',
					secondary: 'var(--bg-secondary)',
					tertiary: 'var(--bg-tertiary)',
					hover: 'var(--bg-hover)',
					active: 'var(--bg-active)',
					/* New surface hierarchy tokens */
					lowest: 'var(--surface-lowest)',
					base: 'var(--surface-base)',
					'container-low': 'var(--surface-container-low)',
					container: 'var(--surface-container)',
					'container-high': 'var(--surface-container-high)',
					'container-highest': 'var(--surface-container-highest)',
					bright: 'var(--surface-bright)',
				},
				border: {
					subtle: 'var(--border-subtle)',
					interactive: 'var(--border-interactive)',
					focus: 'var(--border-focus)',
				},
				accent: {
					DEFAULT: 'var(--color-accent)',
					hover: 'var(--color-accent-hover)',
					light: 'var(--color-accent-light)',
					dark: 'var(--color-accent-dark)',
					primary: 'var(--color-primary)',
					'primary-container': 'var(--color-primary-container)',
				},
				outline: {
					DEFAULT: 'var(--outline)',
					variant: 'var(--outline-variant)',
				},
			},
			boxShadow: {
				ambient: 'var(--shadow-ambient)',
				float: 'var(--shadow-float)',
				glow: 'var(--shadow-glow)',
			},
			// Atlas shapes: 6 small, 10 controls, 12 rows, 18 sections.
			borderRadius: {
				sm: '0.375rem',
				DEFAULT: '0.5rem',
				md: '0.625rem',
				lg: '0.75rem',
				xl: '1.125rem',
			},
			backdropBlur: {
				glass: '20px',
				'glass-subtle': '12px',
			},
			letterSpacing: {
				editorial: '-0.02em',
			},
		},
	},
	plugins: [],
};
