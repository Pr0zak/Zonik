<script>
	import { onMount, onDestroy, tick, untrack } from 'svelte';
	import { page } from '$app/state';
	import { formatSize, formatDuration, formatLongDuration, formatRelativeTime, parseUTC, jobTypeLabel, soulseekState } from '$lib/utils.js';
	import { setParams } from '$lib/urlstate.js';
	import {
		Wifi, WifiOff, Users, Share2, ArrowUpDown, ArrowUp, RotateCcw, Clock, HardDrive, ShieldCheck, ShieldAlert, TrendingUp,
		Activity, Layers, Database, Sparkles, AlertTriangle, SkipForward, ChevronDown, ChevronRight, Trash2, Library, Heart,
		ListMusic, AudioLines, Waves, BarChart3, Trophy, CalendarClock, History, Bot,
	} from 'lucide-svelte';
	import { api } from '$lib/api.js';
	import { confirmAction, addToast } from '$lib/stores.js';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import DataTable from '../../components/ui/DataTable.svelte';
	import StreakCalendar from '../../components/map/StreakCalendar.svelte';
	import ListeningClock from '../../components/stats/ListeningClock.svelte';
	import { Chart, registerables } from 'chart.js';

	Chart.register(...registerables);

	let data = $state(null);
	let insights = $state(null);
	let slsk = $state(null);
	let history = $state(null);
	let loading = $state(true);
	// Set once the first load is done; the period effects below start loading after it.
	let ready = $state(false);

	// ---- Periods live in the URL (DESIGN.md rule 7: Back steps back through them) ----
	const PLAY_PERIODS = [
		{ v: '24h', l: '24 h' },
		{ v: '7d', l: '7 days' },
		{ v: '30d', l: '30 days' },
		{ v: '90d', l: '90 days' },
	];
	const AI_PERIODS = [
		{ v: 7, l: '7 days' },
		{ v: 30, l: '30 days' },
		{ v: 90, l: '90 days' },
	];
	const P2P_PERIODS = [
		{ v: 6, l: '6 h' },
		{ v: 24, l: '24 h' },
		{ v: 72, l: '3 days' },
		{ v: 168, l: '7 days' },
	];
	function pickParam(name, options, fallback) {
		const raw = page.url.searchParams.get(name);
		const hit = options.find((o) => String(o.v) === raw);
		return hit ? hit.v : fallback;
	}
	let playPeriod = $derived(pickParam('plays', PLAY_PERIODS, '7d'));
	let aiDays = $derived(pickParam('ai', AI_PERIODS, 30));
	let historyHours = $derived(pickParam('p2p', P2P_PERIODS, 24));
	const setPlayPeriod = (v) => setParams({ plays: v === '7d' ? null : v });
	const setAiDays = (v) => setParams({ ai: v === 30 ? null : v });
	const setHistoryHours = (v) => setParams({ p2p: v === 24 ? null : v });

	let jobDashboard = $state(null);
	let jobStatusChartEl = $state(null);
	let jobTimelineChartEl = $state(null);
	let jobStatusChart = null;
	let jobTimelineChart = null;

	let playHistory = $state(null);
	let playSeq = 0;
	let playTimelineChartEl = $state(null);
	let playHourlyChartEl = $state(null);
	let playTimelineChart = null;
	let playHourlyChart = null;

	let skipSummary = $state(null);
	let skipRows = $state([]);
	let skipDetailsOpen = $state(false);
	let skipRowsLoading = $state(false);
	let skipSortKey = $state('skip_count');
	let skipSortDir = $state('desc');
	let expandedSkipId = $state(null);

	const skipColumns = [
		{ key: 'title', label: 'Track', sortable: true },
		{ key: 'album', label: 'Album', sortable: true, headerClass: 'hidden md:table-cell' },
		{ key: 'skip_count', label: 'Skips', sortable: true, align: 'right' },
		{ key: 'play_count', label: 'Plays', sortable: true, align: 'right', headerClass: 'hidden sm:table-cell' },
		{ key: 'last_skipped_at', label: 'Last skipped', sortable: true, align: 'right' },
		{ key: 'actions', label: '', width: '96px' },
	];

	// Sorting is client-side: the drill-down pulls every skipped track (capped at 500) once.
	let sortedSkipRows = $derived.by(() => {
		if (!skipSortKey || !skipSortDir) return skipRows;
		const dir = skipSortDir === 'asc' ? 1 : -1;
		const key = skipSortKey;
		return [...skipRows].sort((a, b) => {
			const av = a[key] ?? '';
			const bv = b[key] ?? '';
			if (typeof av === 'number' && typeof bv === 'number') return (av - bv) * dir;
			return String(av).localeCompare(String(bv)) * dir;
		});
	});

	async function loadSkipSummary() {
		try {
			skipSummary = await fetch('/api/live/skips/summary').then(r => r.json());
		} catch (e) {
			console.error('Failed to load skip summary:', e);
		}
	}

	async function loadSkipRows() {
		skipRowsLoading = true;
		try {
			skipRows = await fetch('/api/live/skips?sort=recent&limit=500').then(r => r.json());
		} catch (e) {
			console.error('Failed to load skipped tracks:', e);
		} finally {
			skipRowsLoading = false;
		}
	}

	function toggleSkipDetails() {
		skipDetailsOpen = !skipDetailsOpen;
		if (skipDetailsOpen && !skipRows.length) loadSkipRows();
	}

	function setSkipSort(key, dir) {
		skipSortKey = key;
		skipSortDir = dir;
	}

	async function clearTrackSkips(row) {
		try {
			const res = await fetch(`/api/live/skips/${encodeURIComponent(row.track_id)}/reset`, { method: 'POST' });
			if (!res.ok) throw new Error(`${res.status}`);
			skipRows = skipRows.filter(r => r.track_id !== row.track_id);
			addToast('Skips cleared', 'success');
			loadSkipSummary();
		} catch (e) {
			addToast(`Couldn't clear the skips: ${e.message || 'no answer from the server'}`, 'error');
		}
	}

	async function deleteSkippedTrack(row) {
		if (!(await confirmAction({ title: `Delete "${row.title}"?`, body: 'The file is deleted from disk and the library. This cannot be undone.', confirm: 'Delete track' }))) return;
		try {
			await api.deleteTrack(row.track_id);
			skipRows = skipRows.filter(r => r.track_id !== row.track_id);
			addToast(`Deleted: ${row.title}`, 'success');
			loadSkipSummary();
		} catch (e) {
			addToast(`Couldn't delete the track: ${e.message || 'no answer from the server'}`, 'error');
		}
	}

	// Library search is FTS over title + artist + album, so this lands on the track.
	function skipTrackHref(row) {
		return `/library?search=${encodeURIComponent([row.artist, row.title].filter(Boolean).join(' '))}`;
	}

	let aiUsage = $state(null);
	let aiLoading = $state(false);
	let aiError = $state(null);
	let aiRequestSeq = 0; // monotonic — only the newest response may land
	let aiCostChartEl = $state(null);
	let aiTokensChartEl = $state(null);
	let aiRequestsChartEl = $state(null);
	let aiFeatureChartEl = $state(null);
	let aiCostChart = null;
	let aiTokensChart = null;
	let aiRequestsChart = null;
	let aiFeatureChart = null;

	let peersChartEl = $state(null);
	let transfersChartEl = $state(null);
	let speedChartEl = $state(null);
	let bandwidthChartEl = $state(null);
	let peersChart = null;
	let transfersChart = null;
	let speedChart = null;
	let bandwidthChart = null;

	// ---- Chart theme: the design tokens, read from the CSS, and Barlow ----------
	// One colour per meaning: plays are listening orange, jobs the scheduler
	// violet, Soulseek its blue, states good / warn / crit. Read once, on first build.
	let C = null;
	let chartDefaults = null;
	const FONT = "Barlow, system-ui, -apple-system, 'Segoe UI', sans-serif";

	function tok(name, fallback) {
		const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
		return v || fallback;
	}

	/** A token colour with alpha, for area fills (tokens are #rrggbb). */
	function alpha(color, a) {
		const m = /^#([0-9a-f]{6})$/i.exec(color || '');
		if (!m) return color;
		const n = parseInt(m[1], 16);
		return `rgba(${(n >> 16) & 255}, ${(n >> 8) & 255}, ${n & 255}, ${a})`;
	}

	function ensureTheme() {
		if (C) return;
		C = {
			lib: tok('--src-lib', '#1f9d63'),
			fm: tok('--src-fm', '#d95926'),
			sched: tok('--src-sched', '#7b6cf0'),
			slsk: tok('--src-slsk', '#3987e5'),
			s1: tok('--s1', '#5c9df0'),
			good: tok('--good', '#4cc184'),
			warn: tok('--warn-ink', '#e8b53a'),
			crit: tok('--crit-ink', '#f0a080'),
			muted: tok('--muted', '#a6a49c'),
			grid: tok('--grid', '#2c2c2a'),
			ink: tok('--ink', '#ffffff'),
			ink2: tok('--ink-2', '#c3c2b7'),
			surface: tok('--surface', '#1a1a19'),
			surface2: tok('--surface-2', '#222221'),
		};
		Chart.defaults.font.family = FONT;
		Chart.defaults.font.size = 12;
		Chart.defaults.color = C.muted;
		Chart.defaults.borderColor = C.grid;
		const font = { size: 12, family: FONT };
		chartDefaults = {
			responsive: true,
			maintainAspectRatio: false,
			animation: { duration: 300 },
			interaction: { mode: 'index', intersect: false },
			plugins: {
				legend: {
					labels: { color: C.ink2, font, boxWidth: 12, padding: 10 },
				},
				tooltip: {
					backgroundColor: C.surface2,
					borderColor: C.grid,
					borderWidth: 1,
					titleColor: C.ink,
					bodyColor: C.ink2,
					titleFont: { ...font, weight: '600' },
					bodyFont: font,
					padding: 8,
				},
			},
			scales: {
				x: {
					ticks: { color: C.muted, font, maxRotation: 0, maxTicksLimit: 6 },
					grid: { color: alpha(C.grid, 0.6) },
					border: { color: C.grid },
				},
				y: {
					beginAtZero: true,
					ticks: { color: C.muted, font },
					grid: { color: alpha(C.grid, 0.6) },
					border: { color: C.grid },
				},
			},
		};
	}

	function formatTimestamp(iso) {
		const d = parseUTC(iso);
		return d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
	}

	function formatDateTimestamp(iso) {
		const d = parseUTC(iso);
		return d.toLocaleDateString([], { month: 'short', day: 'numeric' }) + ' ' + d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
	}

	// ---- Text alternatives for the charts -------------------------------------
	function peakIndex(values) {
		let i = 0;
		(values || []).forEach((v, j) => { if ((v || 0) > (values[i] || 0)) i = j; });
		return i;
	}
	const sum = (values) => (values || []).reduce((a, v) => a + (Number(v) || 0), 0);
	const plural = (n, one, many = one + 's') => `${Number(n).toLocaleString()} ${n === 1 ? one : many}`;

	function destroyJobCharts() {
		jobStatusChart?.destroy(); jobStatusChart = null;
		jobTimelineChart?.destroy(); jobTimelineChart = null;
	}

	function jobStatusColor(k) {
		return { completed: C.good, failed: C.crit, running: C.sched, pending: C.warn, cancelled: C.muted }[k] || C.muted;
	}

	let jobStatusEntries = $derived(jobDashboard ? Object.entries(jobDashboard.status_counts || {}).filter(([, v]) => v > 0) : []);

	function buildJobCharts() {
		if (!jobDashboard) return;
		ensureTheme();
		destroyJobCharts();

		// Status distribution donut
		if (jobStatusChartEl && jobStatusEntries.length) {
			const entries = jobStatusEntries;
			jobStatusChart = new Chart(jobStatusChartEl, {
				type: 'doughnut',
				data: {
					labels: entries.map(([k]) => jobTypeLabel(k)),
					datasets: [{
						data: entries.map(([, v]) => v),
						backgroundColor: entries.map(([k]) => jobStatusColor(k)),
						borderColor: C.surface,
						borderWidth: 2,
					}],
				},
				options: {
					responsive: true,
					maintainAspectRatio: false,
					cutout: '65%',
					animation: { duration: 300 },
					plugins: {
						legend: { position: 'right', labels: chartDefaults.plugins.legend.labels },
						tooltip: chartDefaults.plugins.tooltip,
					},
				},
			});
		}

		// Hourly timeline
		if (jobTimelineChartEl && jobDashboard.hourly_timeline?.length) {
			const labels = jobDashboard.hourly_timeline.map(h => `${String(h.hour).padStart(2, '0')}:00`);
			jobTimelineChart = new Chart(jobTimelineChartEl, {
				type: 'bar',
				data: {
					labels,
					datasets: [{
						label: 'Jobs',
						data: jobDashboard.hourly_timeline.map(h => h.count),
						backgroundColor: alpha(C.sched, 0.75),
						borderColor: C.sched,
						borderWidth: 1,
						borderRadius: 3,
					}],
				},
				options: { ...chartDefaults, plugins: { ...chartDefaults.plugins, legend: { display: false } } },
			});
		}
	}

	function destroyPlayCharts() {
		playTimelineChart?.destroy(); playTimelineChart = null;
		playHourlyChart?.destroy(); playHourlyChart = null;
	}

	function playLabel(d) {
		if (playPeriod === '24h') return d.period.split(' ')[1] || d.period;
		return d.period.slice(5); // MM-DD
	}

	let playHourData = $derived.by(() => {
		const hourData = Array(24).fill(0);
		(playHistory?.hourly_distribution || []).forEach(h => { hourData[h.hour] = h.count; });
		return hourData;
	});

	function buildPlayCharts() {
		if (!playHistory) return;
		ensureTheme();
		destroyPlayCharts();

		if (playTimelineChartEl && playHistory.timeline.length > 1) {
			playTimelineChart = new Chart(playTimelineChartEl, {
				type: 'bar',
				data: {
					labels: playHistory.timeline.map(playLabel),
					datasets: [{
						label: 'Plays',
						data: playHistory.timeline.map(d => d.count),
						backgroundColor: alpha(C.fm, 0.75),
						borderColor: C.fm,
						borderWidth: 1,
						borderRadius: 3,
					}],
				},
				options: { ...chartDefaults, plugins: { ...chartDefaults.plugins, legend: { display: false } } },
			});
		}

		if (playHourlyChartEl && playHistory.hourly_distribution.length) {
			playHourlyChart = new Chart(playHourlyChartEl, {
				type: 'bar',
				data: {
					labels: playHourData.map((_, i) => `${String(i).padStart(2, '0')}:00`),
					datasets: [{
						label: 'Plays',
						data: playHourData,
						backgroundColor: alpha(C.fm, 0.75),
						borderColor: C.fm,
						borderWidth: 1,
						borderRadius: 3,
					}],
				},
				options: { ...chartDefaults, plugins: { ...chartDefaults.plugins, legend: { display: false } } },
			});
		}
	}

	async function loadPlayHistory(period) {
		const seq = ++playSeq;
		try {
			const payload = await api.getPlayHistory(period);
			if (seq !== playSeq) return; // a newer period was picked meanwhile
			playHistory = payload;
			await tick();
			buildPlayCharts();
		} catch (e) {
			console.error('Failed to load play history:', e);
		}
	}

	// ---- AI Usage ------------------------------------------------------------
	// Magnitude charts (cost, requests, cost by feature) are one neutral ink; the
	// token stack is three slots told apart by hue and lightness (link blue, grey,
	// white), so no slot borrows a data-source colour with another meaning.
	const AI_FEATURE_LABELS = {
		recommendations: 'Recommendations',
		explainer: 'Explainer',
		playlist_curator: 'Playlist curator',
		download_advisor: 'Download advisor',
		nl_search: 'Plain-language search',
		duplicate_resolver: 'Duplicate resolver',
		insights: 'Insights',
		auto_tagger: 'Auto tagger',
		playlist_gen: 'Playlist generation',
		mood_tagger: 'Mood tagger',
		unknown: 'Unknown',
	};

	function aiFeatureLabel(f) {
		if (!f) return 'Unknown';
		return AI_FEATURE_LABELS[f] || f.replace(/_/g, ' ').replace(/^./, (c) => c.toUpperCase());
	}

	/**
	 * Money formatting that scales precision to magnitude — a single Haiku call
	 * costs a fraction of a cent and toFixed(2) would render it as "$0.00".
	 */
	function formatUSD(value) {
		const n = Number(value);
		if (!Number.isFinite(n) || n === 0) return '$0.00';
		const abs = Math.abs(n);
		if (abs >= 1) return `$${n.toFixed(2)}`;
		if (abs >= 0.01) return `$${n.toFixed(4)}`;
		if (abs < 0.000001) return '<$0.000001';
		return `$${n.toFixed(6).replace(/0+$/, '')}`;
	}

	/**
	 * formatUSD picks precision per value, which is right for a lone figure but
	 * wrong down a column or across an axis: "$5.11" next to "$0.4139" puts the
	 * decimal points in different places and can't be scanned. These two pick ONE
	 * precision for a whole set so the values line up.
	 */
	function usdDigits(max, min) {
		let digits = max >= 0.01 ? 2 : max >= 0.0001 ? 4 : 6;
		// ...but never so coarse that the smallest real value rounds to nothing.
		while (digits < 6 && min > 0 && min < 5 / 10 ** digits) digits++;
		return digits;
	}

	/** Shared precision for a column of values (tables, bar labels). */
	function usdColumn(values) {
		const nums = (values || []).map((v) => Math.abs(Number(v) || 0)).filter((v) => v > 0);
		if (!nums.length) return (v) => `$${(Number(v) || 0).toFixed(2)}`;
		const digits = usdDigits(Math.max(...nums), Math.min(...nums));
		return (v) => `$${(Number(v) || 0).toFixed(digits)}`;
	}

	/**
	 * Axis ticks take precision from the series maximum alone — the tick values
	 * are evenly spaced from zero, so the smallest datum is irrelevant to them
	 * and letting it in just pads every label with noise decimals.
	 */
	function usdAxis(values) {
		const max = Math.max(...(values || []).map((v) => Math.abs(Number(v) || 0)), 0);
		const digits = max >= 0.01 ? 2 : max >= 0.0001 ? 4 : 6;
		return (v) => `$${(Number(v) || 0).toFixed(digits)}`;
	}

	function formatTokens(value) {
		const n = Number(value) || 0;
		if (n >= 1000000) return `${(n / 1000000).toFixed(n >= 10000000 ? 0 : 1)}M`;
		if (n >= 1000) return `${(n / 1000).toFixed(n >= 10000 ? 0 : 1)}k`;
		return String(n);
	}

	function formatLatency(ms) {
		const n = Number(ms) || 0;
		if (n >= 10000) return `${(n / 1000).toFixed(0)} s`;
		if (n >= 1000) return `${(n / 1000).toFixed(1)} s`;
		return `${Math.round(n)} ms`;
	}

	function aiBucketLabel(period) {
		if (!period) return '';
		if (period.includes('T')) return period.slice(11, 16); // HH:00
		return period.slice(5); // MM-DD
	}

	// Direct value labels for the horizontal cost-by-feature bars.
	const aiBarValueLabels = {
		id: 'aiBarValueLabels',
		afterDatasetsDraw(chart) {
			const meta = chart.getDatasetMeta(0);
			if (!meta?.data?.length) return;
			const { ctx } = chart;
			const values = chart.data.datasets[0].data;
			const fmt = usdColumn(values); // one precision, so the labels line up
			ctx.save();
			ctx.font = `12px ${FONT}`;
			ctx.fillStyle = C.ink2;
			ctx.textAlign = 'left';
			ctx.textBaseline = 'middle';
			meta.data.forEach((bar, i) => {
				ctx.fillText(fmt(values[i]), bar.x + 6, bar.y);
			});
			ctx.restore();
		},
	};

	function destroyAICharts() {
		aiCostChart?.destroy(); aiCostChart = null;
		aiTokensChart?.destroy(); aiTokensChart = null;
		aiRequestsChart?.destroy(); aiRequestsChart = null;
		aiFeatureChart?.destroy(); aiFeatureChart = null;
	}

	let aiFeats = $derived([...(aiUsage?.by_feature || [])].sort((a, b) => (b.cost_usd || 0) - (a.cost_usd || 0)));

	function buildAICharts() {
		if (!aiUsage?.summary?.requests) return;
		ensureTheme();
		destroyAICharts();

		const ts = aiUsage.timeseries || [];
		const labels = ts.map((p) => aiBucketLabel(p.period));
		const hue = C.ink2;

		// 1. Cost over time — single series, no legend (the title names it).
		if (aiCostChartEl && ts.length) {
			aiCostChart = new Chart(aiCostChartEl, {
				type: 'line',
				data: {
					labels,
					datasets: [{
						label: 'Cost',
						data: ts.map((p) => p.cost_usd),
						borderColor: hue,
						backgroundColor: alpha(hue, 0.1),
						fill: true,
						tension: 0.3,
						pointRadius: 0,
						pointHoverRadius: 4,
						borderWidth: 2,
					}],
				},
				options: {
					...chartDefaults,
					plugins: {
						...chartDefaults.plugins,
						legend: { display: false },
						tooltip: {
							...chartDefaults.plugins.tooltip,
							callbacks: { label: (c) => ` ${formatUSD(c.parsed.y)}` },
						},
					},
					scales: {
						...chartDefaults.scales,
						y: {
							...chartDefaults.scales.y,
							ticks: { ...chartDefaults.scales.y.ticks, callback: usdAxis(ts.map((p) => p.cost_usd)) },
						},
					},
				},
			});
		}

		// 2. Tokens over time — stacked bar, fixed 3-slot order.
		if (aiTokensChartEl && ts.length) {
			// Cache writes are folded into the input slot rather than given a 4th
			// colour: they bill at 1.25x the input rate, and leaving them out
			// entirely would make the stack undercount the token total.
			const hasCacheWrite = ts.some((p) => (p.cache_write_tokens || 0) > 0);
			const series = [
				{
					label: hasCacheWrite ? 'Input (incl. cache write)' : 'Input',
					color: C.s1,
					value: (p) => (p.input_tokens || 0) + (p.cache_write_tokens || 0),
				},
				{ label: 'Cache read', color: alpha(C.muted, 0.7), value: (p) => p.cache_read_tokens || 0 },
				{ label: 'Output', color: C.ink, value: (p) => p.output_tokens || 0 },
			];
			aiTokensChart = new Chart(aiTokensChartEl, {
				type: 'bar',
				data: {
					labels,
					datasets: series.map((s) => ({
						label: s.label,
						data: ts.map(s.value),
						backgroundColor: s.color,
						borderColor: C.surface, // 2px surface gap between stacked segments
						borderWidth: { top: 2 },
						borderSkipped: false,
						borderRadius: 2,
					})),
				},
				options: {
					...chartDefaults,
					plugins: {
						...chartDefaults.plugins,
						legend: { ...chartDefaults.plugins.legend, display: true, position: 'bottom' },
						tooltip: {
							...chartDefaults.plugins.tooltip,
							callbacks: { label: (c) => ` ${c.dataset.label}: ${(c.parsed.y || 0).toLocaleString()}` },
						},
					},
					scales: {
						x: { ...chartDefaults.scales.x, stacked: true },
						y: {
							...chartDefaults.scales.y,
							stacked: true,
							ticks: { ...chartDefaults.scales.y.ticks, callback: (v) => formatTokens(v) },
						},
					},
				},
			});
		}

		// 3. Requests over time — its own chart, never a second axis on cost.
		if (aiRequestsChartEl && ts.length) {
			aiRequestsChart = new Chart(aiRequestsChartEl, {
				type: 'bar',
				data: {
					labels,
					datasets: [{
						label: 'Requests',
						data: ts.map((p) => p.requests),
						backgroundColor: alpha(hue, 0.75),
						borderRadius: 3,
						borderSkipped: false,
					}],
				},
				options: {
					...chartDefaults,
					plugins: {
						...chartDefaults.plugins,
						legend: { display: false },
						tooltip: {
							...chartDefaults.plugins.tooltip,
							callbacks: { label: (c) => ` ${c.parsed.y} request${c.parsed.y === 1 ? '' : 's'}` },
						},
					},
				},
			});
		}

		// 4. Cost by feature — horizontal bars, one hue, sorted desc, direct labels.
		const feats = aiFeats;
		if (aiFeatureChartEl && feats.length) {
			aiFeatureChart = new Chart(aiFeatureChartEl, {
				type: 'bar',
				data: {
					labels: feats.map((f) => aiFeatureLabel(f.feature)),
					datasets: [{
						label: 'Cost',
						data: feats.map((f) => f.cost_usd || 0),
						backgroundColor: alpha(hue, 0.75),
						borderRadius: 4,
						borderSkipped: false,
						barThickness: 14,
					}],
				},
				options: {
					...chartDefaults,
					indexAxis: 'y',
					interaction: { mode: 'nearest', intersect: true },
					layout: { padding: { right: 72 } },
					plugins: {
						...chartDefaults.plugins,
						legend: { display: false },
						tooltip: {
							...chartDefaults.plugins.tooltip,
							callbacks: {
								label: (c) => {
									const f = feats[c.dataIndex];
									return ` ${formatUSD(f.cost_usd)} for ${f.requests} call${f.requests === 1 ? '' : 's'}`;
								},
							},
						},
					},
					scales: {
						// Every bar carries its own value label, so a value axis would
						// encode the same numbers twice.
						x: { ...chartDefaults.scales.x, display: false },
						y: {
							...chartDefaults.scales.y,
							grid: { display: false },
							ticks: { ...chartDefaults.scales.y.ticks, color: C.ink2 },
						},
					},
				},
				plugins: [aiBarValueLabels],
			});
		}
	}

	async function loadAIUsage(days) {
		// Period buttons fire faster than the 90d query returns, and the slower
		// request can resolve last — stamp each one and drop stale replies so
		// aiUsage can never disagree with the highlighted period.
		const seq = ++aiRequestSeq;
		aiLoading = true;
		aiError = null;
		destroyAICharts();
		try {
			const payload = await api.getAIUsageDashboard(days);
			if (seq !== aiRequestSeq) return; // superseded
			aiUsage = payload;
		} catch (e) {
			if (seq !== aiRequestSeq) return;
			console.error('Failed to load AI usage:', e);
			// Surfaced, not swallowed: the likeliest cause is a missing
			// ai_usage table (migration not run), and a blank card hides that.
			aiError = e?.message || 'Could not load AI usage.';
		} finally {
			if (seq === aiRequestSeq) {
				aiLoading = false;
				await tick();
				buildAICharts();
			}
		}
	}

	function destroyHistoryCharts() {
		peersChart?.destroy(); peersChart = null;
		transfersChart?.destroy(); transfersChart = null;
		speedChart?.destroy(); speedChart = null;
		bandwidthChart?.destroy(); bandwidthChart = null;
	}

	function line(label, values, color, fillAlpha = 0.08) {
		return {
			label,
			data: values,
			borderColor: color,
			backgroundColor: alpha(color, fillAlpha),
			fill: true,
			tension: 0.3,
			pointRadius: 0,
			borderWidth: 1.5,
		};
	}

	function speedTick(v) {
		if (v >= 1048576) return (v / 1048576).toFixed(1) + ' MB/s';
		if (v >= 1024) return (v / 1024).toFixed(0) + ' KB/s';
		return v + ' B/s';
	}

	function bytesTick(v) {
		if (v >= 1073741824) return (v / 1073741824).toFixed(1) + ' GB';
		if (v >= 1048576) return (v / 1048576).toFixed(0) + ' MB';
		if (v >= 1024) return (v / 1024).toFixed(0) + ' KB';
		return v + ' B';
	}

	let historyLabels = $derived((history || []).map(s => historyHours > 48 ? formatDateTimestamp(s.timestamp) : formatTimestamp(s.timestamp)));

	function buildCharts() {
		destroyHistoryCharts();
		if (!history?.length) return;
		ensureTheme();

		const labels = historyLabels;
		const yTicks = (callback) => ({
			...chartDefaults,
			scales: { ...chartDefaults.scales, y: { ...chartDefaults.scales.y, ticks: { ...chartDefaults.scales.y.ticks, callback } } },
		});

		if (peersChartEl) {
			peersChart = new Chart(peersChartEl, {
				type: 'line',
				data: {
					labels,
					datasets: [
						line('Peers', history.map(s => s.peers), C.slsk, 0.12),
						line('Searches', history.map(s => s.active_searches), C.ink2, 0.04),
					],
				},
				options: { ...chartDefaults },
			});
		}

		if (transfersChartEl) {
			transfersChart = new Chart(transfersChartEl, {
				type: 'line',
				data: {
					labels,
					datasets: [
						line('Active', history.map(s => s.active_transfers), C.slsk, 0.12),
						line('Queued', history.map(s => s.queued_transfers), C.warn, 0.04),
						line('Completed', history.map(s => s.completed_transfers), C.good, 0.04),
						line('Failed', history.map(s => s.failed_transfers), C.crit, 0.04),
					],
				},
				options: { ...chartDefaults },
			});
		}

		if (speedChartEl) {
			speedChart = new Chart(speedChartEl, {
				type: 'line',
				data: { labels, datasets: [line('Speed', history.map(s => s.speed), C.slsk, 0.12)] },
				options: yTicks(speedTick),
			});
		}

		if (bandwidthChartEl) {
			bandwidthChart = new Chart(bandwidthChartEl, {
				type: 'line',
				data: { labels, datasets: [line('Bytes transferred', history.map(s => s.bytes_transferred), C.slsk, 0.12)] },
				options: yTicks(bytesTick),
			});
		}
	}

	let historySeq = 0;
	async function loadHistory(hours) {
		const seq = ++historySeq;
		try {
			const payload = await fetch(`/api/download/soulseek-stats/history?hours=${hours}`).then(r => r.json());
			if (seq !== historySeq) return;
			history = payload;
			await tick();
			buildCharts();
		} catch (e) {
			console.error('Failed to load stats history:', e);
		}
	}

	// Each period loads when it changes in the URL (a pill, Back, or a reload).
	$effect(() => {
		const p = playPeriod;
		if (!ready) return;
		untrack(() => loadPlayHistory(p));
	});
	$effect(() => {
		const d = aiDays;
		if (!ready) return;
		untrack(() => loadAIUsage(d));
	});
	$effect(() => {
		const h = historyHours;
		if (!ready) return;
		untrack(() => loadHistory(h));
	});

	onMount(async () => {
		// The weekly listening summary (moved here from the dashboard); slow, so it loads on its own.
		api.getInsights().then((d) => insights = d).catch(() => {});
		try {
			[data, slsk, jobDashboard] = await Promise.all([
				fetch('/api/library/stats/detailed').then(r => r.json()),
				fetch('/api/download/soulseek-stats').then(r => r.json()).catch(() => null),
				api.getJobDashboard().catch(() => null),
			]);
		} catch (e) {
			console.error('Failed to load stats:', e);
		}
		// Set loading=false first so {#if} blocks render canvas elements
		loading = false;
		ready = true;
		loadSkipSummary();
		await tick();
		buildJobCharts();
	});

	// NOT the onMount return value: onMount above is async, so it resolves to a
	// Promise and Svelte discards any function it returns. Chart.js instances
	// would otherwise outlive the page, each holding a ResizeObserver.
	onDestroy(() => {
		destroyHistoryCharts();
		destroyPlayCharts();
		destroyAICharts();
		destroyJobCharts();
	});

	function barWidth(value, max) {
		if (!max) return '0%';
		return Math.max(2, (value / max) * 100) + '%';
	}

	// One shared precision per cost column, so the decimal points align down it.
	let aiModelCost = $derived(usdColumn((aiUsage?.by_model || []).map((m) => m.cost_usd)));
	let aiRecentCost = $derived(usdColumn((aiUsage?.recent || []).map((r) => r.cost_usd)));

	let maxFmt = $derived(data?.formats ? Math.max(...Object.values(data.formats), 1) : 1);
	let maxArt = $derived(data?.top_artists?.length ? data.top_artists[0].count : 1);
	let maxGenre = $derived(data?.genres?.length ? data.genres[0].count : 1);
	// Lossy ranges low to high, then lossless (the server's /stats/detailed buckets).
	const BR_ORDER = ['< 128', '128-255', '256-319', '320+', 'Lossless'];
	let maxBr = $derived(data?.bitrates ? Math.max(...Object.values(data.bitrates), 1) : 1);
	let maxYear = $derived(data?.years?.length ? Math.max(...data.years.map(y => y.count)) : 1);

	// Lossless formats in the library ink, lossy greyed: the same split as the dashboard's format bar.
	const LOSSLESS = new Set(['flac', 'wav', 'alac', 'aiff']);
	let losslessPct = $derived.by(() => {
		if (!data?.tracks) return 0;
		const n = [...LOSSLESS].reduce((a, f) => a + (data.formats?.[f] || 0), 0);
		return (n / data.tracks) * 100;
	});

	// Year bars: touch, drag or point to read one year; the summary stands in otherwise.
	let yearPick = $state(null);
	let yearPeak = $derived(data?.years?.length ? data.years[peakIndex(data.years.map(y => y.count))] : null);
	function pickYear(e) {
		const years = data?.years;
		if (!years?.length) return;
		const r = e.currentTarget.getBoundingClientRect();
		const i = Math.floor(((e.clientX - r.left) / r.width) * years.length);
		yearPick = years[Math.max(0, Math.min(years.length - 1, i))];
	}

	function formatUptime(seconds) {
		if (!seconds) return '—';
		const d = Math.floor(seconds / 86400);
		const h = Math.floor((seconds % 86400) / 3600);
		const m = Math.floor((seconds % 3600) / 60);
		if (d > 0) return `${d} d ${h} h`;
		if (h > 0) return `${h} h ${m} min`;
		return `${m} min`;
	}

	function formatSpeed(bps) {
		if (bps > 1048576) return `${(bps / 1048576).toFixed(1)} MB/s`;
		if (bps > 1024) return `${(bps / 1024).toFixed(0)} KB/s`;
		return `${bps} B/s`;
	}

	let showAllPeers = $state(false);
	let resettingRep = $state(false);

	async function resetReputation() {
		resettingRep = true;
		try {
			const res = await fetch('/api/download/reset-reputation', { method: 'POST' });
			const d = await res.json();
			slsk = await fetch('/api/download/soulseek-stats').then(r => r.json()).catch(() => slsk);
			addToast(`Reputation reset (${d.cleared} entries cleared)`, 'success');
		} catch (e) {
			addToast(`Couldn't reset the reputation: ${e?.message || 'no answer from the server'}`, 'error');
		} finally {
			resettingRep = false;
		}
	}

	// ---- Chart descriptions (aria-label sentences) ----------------------------
	let playTimelineAria = $derived.by(() => {
		const tl = playHistory?.timeline || [];
		if (tl.length < 2) return '';
		const vals = tl.map(d => d.count);
		const i = peakIndex(vals);
		const unit = playPeriod === '24h' ? 'hour' : 'day';
		return `Bar chart of plays per ${unit} from ${playLabel(tl[0])} to ${playLabel(tl[tl.length - 1])}: ${plural(sum(vals), 'play')} in all, most at ${playLabel(tl[i])} with ${plural(vals[i], 'play')}.`;
	});
	let playHourlyAria = $derived.by(() => {
		const i = peakIndex(playHourData);
		return `Bar chart of plays by hour of day: most at ${String(i).padStart(2, '0')}:00 with ${plural(playHourData[i], 'play')}.`;
	});
	let jobStatusAria = $derived(`Doughnut chart of jobs in the last 24 h by status: ${jobStatusEntries.map(([k, v]) => `${v.toLocaleString()} ${jobTypeLabel(k).toLowerCase()}`).join(', ')}.`);
	let jobTimelineAria = $derived.by(() => {
		const tl = jobDashboard?.hourly_timeline || [];
		if (!tl.length) return '';
		const vals = tl.map(h => h.count);
		const i = peakIndex(vals);
		return `Bar chart of jobs per hour: ${plural(sum(vals), 'job')} in all, most at ${String(tl[i].hour).padStart(2, '0')}:00 with ${plural(vals[i], 'job')}.`;
	});
	let aiTs = $derived(aiUsage?.timeseries || []);
	let aiCostAria = $derived.by(() => {
		if (!aiTs.length) return '';
		const vals = aiTs.map(p => p.cost_usd || 0);
		const i = peakIndex(vals);
		return `Line chart of estimated AI cost over the last ${aiDays} days: ${formatUSD(sum(vals))} in all, highest ${formatUSD(vals[i])} at ${aiBucketLabel(aiTs[i].period)}.`;
	});
	let aiRequestsAria = $derived.by(() => {
		if (!aiTs.length) return '';
		const vals = aiTs.map(p => p.requests || 0);
		const i = peakIndex(vals);
		return `Bar chart of AI requests over the last ${aiDays} days: ${plural(sum(vals), 'request')} in all, most at ${aiBucketLabel(aiTs[i].period)} with ${vals[i].toLocaleString()}.`;
	});
	let aiTokensAria = $derived.by(() => {
		if (!aiTs.length) return '';
		const input = sum(aiTs.map(p => (p.input_tokens || 0) + (p.cache_write_tokens || 0)));
		return `Stacked bar chart of AI tokens over the last ${aiDays} days: ${formatTokens(input)} input, ${formatTokens(sum(aiTs.map(p => p.cache_read_tokens)))} cache read, ${formatTokens(sum(aiTs.map(p => p.output_tokens)))} output.`;
	});
	let aiFeatureAria = $derived(`Bar chart of estimated AI cost by feature: ${aiFeats.map(f => `${aiFeatureLabel(f.feature)} ${formatUSD(f.cost_usd)}`).join(', ')}.`);
	function rangeAria(kind, series) {
		if (!history?.length) return '';
		const parts = series.map(([name, key, fmt = (v) => (v || 0).toLocaleString()]) => {
			const vals = history.map(s => s[key] || 0);
			return `${name} from ${fmt(Math.min(...vals))} to ${fmt(Math.max(...vals))}, now ${fmt(vals[vals.length - 1])}`;
		});
		return `Line chart of ${kind} over the last ${historyHours} h: ${parts.join('; ')}.`;
	}
	let peersAria = $derived(rangeAria('peers and searches', [['peers', 'peers'], ['searches', 'active_searches']]));
	let transfersAria = $derived(rangeAria('transfers', [['active', 'active_transfers'], ['queued', 'queued_transfers'], ['completed', 'completed_transfers'], ['failed', 'failed_transfers']]));
	let speedAria = $derived(rangeAria('transfer speed', [['speed', 'speed', speedTick]]));
	let bandwidthAria = $derived(rangeAria('bytes transferred', [['bytes', 'bytes_transferred', bytesTick]]));
</script>

{#snippet pills(options, value, onpick, label)}
	<div class="pills" role="group" aria-label={label}>
		{#each options as o (o.v)}
			<button type="button" class="pill" aria-pressed={value === o.v} onclick={() => { if (value !== o.v) onpick(o.v); }}>{o.l}</button>
		{/each}
	</div>
{/snippet}

{#snippet hbar(label, count, max, cls = '', title = '')}
	<div class="hrow">
		<span class="hl" title={title || label}>{label}</span>
		<span class="ht"><i class={cls} style="width: {barWidth(count, max)}"></i></span>
		<span class="hv">{count.toLocaleString()}</span>
	</div>
{/snippet}

{#snippet chart(title, aria, setEl, height = 192, empty = '')}
	<figure class="chart">
		<figcaption>{title}</figcaption>
		{#if empty}
			<p class="empty">{empty}</p>
		{:else}
			<!-- Chart.js draws on the canvas; the label is its text alternative (svelte counts canvas as interactive). -->
			<div style="height: {height}px">
				<!-- svelte-ignore a11y_no_interactive_element_to_noninteractive_role -->
				<canvas role="img" aria-label={aria} {@attach setEl}></canvas>
			</div>
		{/if}
	</figure>
{/snippet}

<div class="stats">
	<PageHeader title="Library stats" />

	{#if loading}
		<div class="grid">
			<Skeleton class="h-48 rounded-[18px]" />
			<Skeleton class="h-48 rounded-[18px]" />
			<Skeleton class="h-64 rounded-[18px]" />
			<Skeleton class="h-64 rounded-[18px]" />
		</div>
	{:else if !data}
		<Section source="sys" icon={AlertTriangle} title="The stats didn't load">
			<p class="lead">The server didn't answer with the library figures. <button class="inl" onclick={() => location.reload()}>Try again</button></p>
		</Section>
	{:else}
		<div class="grid">
			{#if insights && !insights.error && insights.summary}
				<Section source="fm" icon={Sparkles} from="From your listening" title="This week's listening" class="wide"
					aside={insights.play_count ? plural(insights.play_count, 'play') : ''}>
					<p class="lead max-w-prose">{insights.summary}</p>
					{#if insights.highlights?.length}
						<ul class="hl-list">
							{#each insights.highlights as highlight}
								<li>{highlight}</li>
							{/each}
						</ul>
					{/if}
				</Section>
			{/if}

			<!-- Library -->
			<Section source="lib" icon={Library} from="From your library" title="Library" href="/library">
				<p class="lead">
					<b>{data.tracks.toLocaleString()}</b> tracks by <b>{data.artists.toLocaleString()}</b> artists on
					<b>{data.albums.toLocaleString()}</b> albums: <b>{formatSize(data.total_size_bytes)}</b> on disk,
					<b>{formatLongDuration(data.total_duration_seconds)}</b> of music.
				</p>
				<a href="/favorites" class="zrow">
					<span class="ic acc"><Heart class="w-5 h-5" /></span>
					<span class="tx"><b>{plural(data.favorites, 'favorite')}</b><span>Tracks you starred in any app</span></span>
					<ChevronRight class="w-5 h-5 text-[var(--muted)]" />
				</a>
				<a href="/playlists" class="zrow">
					<span class="ic acc"><ListMusic class="w-5 h-5" /></span>
					<span class="tx"><b>{plural(data.playlists, 'playlist')}</b><span>Smart and manual playlists, shared with your apps</span></span>
					<ChevronRight class="w-5 h-5 text-[var(--muted)]" />
				</a>

				<h3 class="sub">Formats{#if Object.keys(data.formats).length}<span>, {plural(Object.keys(data.formats).length, 'codec')}</span>{/if}</h3>
				{#if data.tracks > 0}
					<div class="fbar" role="img" aria-label="Lossless {losslessPct.toFixed(1)}%, lossy {(100 - losslessPct).toFixed(1)}% of tracks">
						<i class="ll" style="width: {losslessPct}%"></i><i class="ly" style="flex: 1"></i>
					</div>
					<p class="barl">
						<span><span class="key ll"></span>Lossless <span class="v">{losslessPct.toFixed(1)}%</span></span>
						<span><span class="key ly"></span>Lossy <span class="v">{(100 - losslessPct).toFixed(1)}%</span></span>
					</p>
				{/if}
				<div class="bars">
					{#each Object.entries(data.formats).sort((a, b) => b[1] - a[1]) as [fmt, count]}
						{@const pct = data.tracks ? ((count / data.tracks) * 100).toFixed(1) : '0.0'}
						{@render hbar(fmt.toUpperCase(), count, maxFmt, LOSSLESS.has(fmt) ? 'll' : 'ly', `${fmt.toUpperCase()}: ${pct}% of tracks`)}
					{:else}
						<p class="empty">No tracks yet. Scan your library to fill this in.</p>
					{/each}
				</div>
			</Section>

			<!-- Analyzer -->
			<Section source="an" icon={AudioLines} from="From the analyzer" title="Audio analysis">
				{#if data.tracks > 0}
					{@const aPct = (data.analyzed / data.tracks) * 100}
					{@const ePct = (data.embedded / data.tracks) * 100}
					<div class="zrow">
						<span class="ic acc"><Activity class="w-5 h-5" /></span>
						<span class="tx">
							<b><span>{data.analyzed.toLocaleString()}</span> of {data.tracks.toLocaleString()} tracks analyzed</b>
							<span>{aPct.toFixed(1)}% have tempo, key and loudness</span>
							<span class="bar" role="progressbar" aria-label="Audio analyzed" aria-valuenow={Math.round(aPct)} aria-valuemin="0" aria-valuemax="100"><i style="width: {aPct}%"></i></span>
						</span>
					</div>
					<div class="zrow">
						<span class="ic acc"><Waves class="w-5 h-5" /></span>
						<span class="tx">
							<b><span>{data.embedded.toLocaleString()}</span> of {data.tracks.toLocaleString()} with sound-alike data</b>
							<span>{ePct.toFixed(1)}% can be matched by how they sound</span>
							<span class="bar" role="progressbar" aria-label="Sound-alike data" aria-valuenow={Math.round(ePct)} aria-valuemin="0" aria-valuemax="100"><i style="width: {ePct}%"></i></span>
						</span>
					</div>
				{:else}
					<p class="empty">Nothing to analyze yet. The analyzer reads tracks once the library has some.</p>
				{/if}
			</Section>

			<Section source="lib" icon={Users} from="From your library" title="Top artists">
				<div class="bars">
					{#each data.top_artists as artist}
						{@render hbar(artist.name, artist.count, maxArt, 'll')}
					{:else}
						<p class="empty">No artists yet. They show here once your library has tracks.</p>
					{/each}
				</div>
			</Section>

			<Section source="lib" icon={Library} from="From your library" title="Top genres">
				<div class="bars">
					{#each data.genres as genre}
						{@render hbar(genre.name, genre.count, maxGenre, 'll')}
					{:else}
						<p class="empty">No genres yet. Metadata Enrichment fills in missing genres.</p>
					{/each}
				</div>
			</Section>

			<Section source="lib" icon={BarChart3} from="From your library" title="Bitrates">
				<div class="bars">
					{#each BR_ORDER.filter((r) => data.bitrates[r]) as range (range)}
						{@render hbar(range === 'Lossless' ? 'Lossless' : `${range} kbps`, data.bitrates[range], maxBr, range === 'Lossless' ? 'll' : 'ly')}
					{:else}
						<p class="empty">No bitrates yet. They show here once your library has tracks.</p>
					{/each}
				</div>
			</Section>

			<Section source="lib" icon={CalendarClock} from="From your library" title="Release years">
				{#if data.years.length}
					<!-- svelte-ignore a11y_no_static_element_interactions -->
					<div class="years" role="img"
						aria-label="Tracks by release year from {data.years[0].year} to {data.years[data.years.length - 1].year}; most from {yearPeak?.year} with {plural(yearPeak?.count || 0, 'track')}."
						onpointerdown={pickYear} onpointermove={pickYear} onpointerleave={() => (yearPick = null)}>
						{#each data.years as yr}
							<span class:on={yearPick?.year === yr.year} style="height: {barWidth(yr.count, maxYear)}"></span>
						{/each}
					</div>
					<div class="yaxis"><span>{data.years[0]?.year}</span><span>{data.years[data.years.length - 1]?.year}</span></div>
					<p class="readout" aria-live="polite">
						{#if yearPick}<b>{yearPick.year}</b>: {plural(yearPick.count, 'track')}
						{:else}Most tracks from <b>{yearPeak?.year}</b> ({plural(yearPeak?.count || 0, 'track')}). Touch or point at a bar to read its year.{/if}
					</p>
				{:else}
					<p class="empty">No release years yet. Tags with a year fill this in.</p>
				{/if}
			</Section>

			<!-- Listening history -->
			{#if playHistory}
				<Section source="fm" icon={Activity} from="From your listening" title="Listening history" class="wide"
					aside={plural(playHistory.total_plays || 0, 'play')}>
					{@render pills(PLAY_PERIODS, playPeriod, setPlayPeriod, 'Listening period')}
					{#if !playHistory.total_plays}
						<p class="empty">No plays in this period. Plays from the phone, the watch and other apps fill this in.</p>
					{:else}
						<div class="two">
							{@render chart('Plays over time', playTimelineAria, (el) => { playTimelineChartEl = el; return () => { playTimelineChartEl = null; }; }, 192,
								playHistory.timeline.length > 1 ? '' : 'Plays fall in one time slot so far; the chart needs two.')}
							{@render chart('By hour of day', playHourlyAria, (el) => { playHourlyChartEl = el; return () => { playHourlyChartEl = null; }; })}
						</div>
						{#if playHistory.top_tracks.length}
							<div class="two">
								<div>
									<h3 class="sub">Top tracks in this period</h3>
									<ol class="rank">
										{#each playHistory.top_tracks.slice(0, 10) as track, i}
											<li><span class="n">{i + 1}</span><span class="t">{track.title}<small>{track.artist || 'Unknown'}</small></span><span class="v">{track.plays}×</span></li>
										{/each}
									</ol>
								</div>
								<div>
									<h3 class="sub">Top artists in this period</h3>
									<ol class="rank">
										{#each playHistory.top_artists.slice(0, 10) as artist, i}
											<li><span class="n">{i + 1}</span><span class="t">{artist.name}</span><span class="v">{artist.plays}×</span></li>
										{/each}
									</ol>
								</div>
							</div>
						{/if}
					{/if}
				</Section>
			{/if}

			<Section source="fm" icon={Trophy} from="From your listening" title="Most played">
				{#if data.most_played.length}
					<ol class="rank">
						{#each data.most_played as track, i}
							<li><span class="n">{i + 1}</span><span class="t">{track.title}<small>{track.artist || 'Unknown'}</small></span><span class="v">{track.plays}×</span></li>
						{/each}
					</ol>
				{:else}
					<p class="empty">Nothing played yet. Plays from your apps fill this in.</p>
				{/if}
			</Section>

			<!-- Skips -->
			{#if skipSummary}
				<Section source="fm" icon={SkipForward} from="From your listening" title="Skips">
					<p class="lead">
						<b>{plural(skipSummary.tracks_with_skips, 'track')}</b> {skipSummary.tracks_with_skips === 1 ? 'has' : 'have'} skips,
						<b>{plural(skipSummary.active_skips, 'active skip')}</b> in all; <b>{skipSummary.skipped_7d.toLocaleString()}</b> skipped in the last 7 days.
					</p>
					<p class="note">A skip is a track stopped before halfway on the phone or watch; each full listen cancels one.</p>

					{#if skipSummary.top_artists.length}
						<h3 class="sub">Most-skipped artists</h3>
						<ol class="rank">
							{#each skipSummary.top_artists as artist, i}
								<li><span class="n">{i + 1}</span><span class="t">{artist.name}<small>{plural(artist.tracks, 'track')}</small></span><span class="v">{plural(artist.skips, 'skip')}</span></li>
							{/each}
						</ol>
					{/if}

					<button onclick={toggleSkipDetails} class="disc" aria-expanded={skipDetailsOpen}>
						{#if skipDetailsOpen}<ChevronDown class="w-4 h-4" />{:else}<ChevronRight class="w-4 h-4" />{/if}
						{skipDetailsOpen ? 'Hide' : 'Show'} skipped tracks
					</button>

					{#if skipDetailsOpen}
						<div class="mt-2">
							{#if skipRowsLoading}
								<Skeleton variant="table-row" count={5} />
							{:else}
								<DataTable
									columns={skipColumns}
									rows={sortedSkipRows}
									rowKey={(r) => r.track_id}
									sortKey={skipSortKey}
									sortDir={skipSortDir}
									onsort={setSkipSort}
									onrowclick={(r) => expandedSkipId = expandedSkipId === r.track_id ? null : r.track_id}
									viewport="32rem"
								>
									{#snippet row(r)}
										<td class="px-3 py-2 max-w-0 w-1/2">
											<a href={skipTrackHref(r)} onclick={(e) => e.stopPropagation()}
												class="block truncate text-[var(--ink)] hover:underline" title="Open in library">{r.title}</a>
											<p class="truncate text-xs text-[var(--muted)]">{r.artist || 'Unknown'}</p>
										</td>
										<td class="px-3 py-2 hidden md:table-cell max-w-0 truncate text-[var(--ink-2)]">{r.album || '—'}</td>
										<td class="px-3 py-2 text-right font-semibold text-[var(--ink)]">{r.skip_count}</td>
										<td class="px-3 py-2 text-right text-[var(--ink-2)] hidden sm:table-cell">{r.play_count}</td>
										<td class="px-3 py-2 text-right text-xs text-[var(--muted)] whitespace-nowrap">{formatRelativeTime(r.last_skipped_at)}</td>
										<td class="px-1 py-1 text-right whitespace-nowrap">
											<button onclick={(e) => { e.stopPropagation(); clearTrackSkips(r); }}
												class="ibtn" title="Clear skips" aria-label="Clear skips for {r.title}">
												<RotateCcw class="w-4 h-4" />
											</button>
											<button onclick={(e) => { e.stopPropagation(); deleteSkippedTrack(r); }}
												class="ibtn crit" title="Delete track" aria-label="Delete {r.title}">
												<Trash2 class="w-4 h-4" />
											</button>
										</td>
									{/snippet}
									{#snippet expandRow(r)}
										{#if expandedSkipId === r.track_id}
											<tr>
												<td colspan={skipColumns.length} class="px-3 pb-3 pt-1">
													<dl class="facts">
														<div><dt>Album</dt><dd class="truncate">{r.album || '—'}</dd></div>
														<div><dt>Genre</dt><dd class="truncate">{r.genre || '—'}</dd></div>
														<div><dt>Year</dt><dd>{r.year || '—'}</dd></div>
														<div><dt>Length</dt><dd>{r.duration ? formatDuration(r.duration) : '—'}</dd></div>
														<div><dt>Format</dt><dd>{r.format ? r.format.toUpperCase() : '—'}{#if r.bitrate}, {r.bitrate} kbps{/if}</dd></div>
														<div><dt>Rating</dt><dd>{r.rating ? `${r.rating} of 5 stars` : '—'}{#if r.starred}, favorite{/if}</dd></div>
														<div><dt>Last played</dt><dd>{r.last_played_at ? formatRelativeTime(r.last_played_at) : 'Never'}</dd></div>
														<div><dt>Skip rate</dt><dd>{r.skip_count + r.play_count ? Math.round(100 * r.skip_count / (r.skip_count + r.play_count)) + '%' : '—'}</dd></div>
													</dl>
												</td>
											</tr>
										{/if}
									{/snippet}
									{#snippet empty()}
										<p class="text-sm text-[var(--muted)]">No skipped tracks yet.</p>
									{/snippet}
								</DataTable>
							{/if}
						</div>
					{/if}
				</Section>
			{/if}

			<!-- Listening habits (moved from the Music Map) -->
			<Section source="fm" icon={Clock} from="From your listening" title="Listening habits" class="wide">
				<h3 class="sub">Daily streak</h3>
				<StreakCalendar />
				<h3 class="sub mt-5">Listening clock</h3>
				<ListeningClock />
			</Section>

			<!-- AI Usage -->
			{#if aiUsage || aiError}
				<Section source="sys" icon={Bot} from="From the AI features" title="AI usage" class="wide"
					aside={aiUsage?.summary?.requests ? plural(aiUsage.summary.requests, 'call') : ''}>
					{@render pills(AI_PERIODS, aiDays, setAiDays, 'AI usage period')}

					{#if aiError}
						<div class="zrow">
							<span class="ic crit"><AlertTriangle class="w-5 h-5" /></span>
							<span class="tx">
								<b>Couldn't load the AI usage</b>
								<span>{aiError}. If the server was just upgraded, the <code>ai_usage</code> migration may not have run yet.</span>
							</span>
						</div>
					{:else if !aiUsage.summary?.requests}
						<p class="empty">
							No AI calls recorded yet. AI playlists, recommendations and the other AI features fill this in.
							{#if aiUsage.all_time?.requests}
								None in the last {aiDays} days; {plural(aiUsage.all_time.requests, 'call')} in all, costing {formatUSD(aiUsage.all_time.cost_usd)}.
							{/if}
						</p>
					{:else}
						{@const s = aiUsage.summary}
						{@const cache = (s.cache_read_tokens || 0) + (s.cache_write_tokens || 0)}
						<div class:dim={aiLoading}>
							<p class="lead">
								<b>{plural(s.requests, 'call')}</b> in the last {aiDays} days, about <b>{formatUSD(s.cost_usd)}</b> estimated,
								answering in <b>{formatLatency(s.avg_latency_ms)}</b> on average. They used <b>{formatTokens(s.total_tokens)}</b> tokens:
								{formatTokens(s.input_tokens)} in, {formatTokens(s.output_tokens)} out{#if cache > 0}, {formatTokens(cache)} cache{/if}.
								All time: {plural(aiUsage.all_time?.requests || 0, 'call')}, {formatUSD(aiUsage.all_time?.cost_usd)}.
							</p>
							<p class="lead" style="color: {s.errors ? 'var(--crit-ink)' : 'var(--ink-2)'}">
								{#if s.errors}<AlertTriangle class="w-4 h-4 inline -mt-0.5" /> {/if}<b style="color: inherit">{((s.error_rate || 0) * 100).toFixed(1)}%</b> failed ({s.errors || 0} calls).
							</p>

							<div class="two">
								{@render chart('Estimated cost over time', aiCostAria, (el) => { aiCostChartEl = el; return () => { aiCostChartEl = null; }; })}
								{@render chart('Requests over time', aiRequestsAria, (el) => { aiRequestsChartEl = el; return () => { aiRequestsChartEl = null; }; })}
								{@render chart('Tokens over time', aiTokensAria, (el) => { aiTokensChartEl = el; return () => { aiTokensChartEl = null; }; }, 220)}
								{@render chart('Cost by feature', aiFeatureAria, (el) => { aiFeatureChartEl = el; return () => { aiFeatureChartEl = null; }; }, Math.max(192, (aiUsage.by_feature?.length || 1) * 30 + 40))}
							</div>

							{#if aiUsage.by_model?.length}
								<h3 class="sub">By model</h3>
								<div class="tscroll">
									<table class="tbl">
										<thead><tr><th class="l">Model</th><th>Calls</th><th>In</th><th>Out</th><th>Cost</th></tr></thead>
										<tbody>
											{#each aiUsage.by_model as m}
												<tr>
													<td class="l" title={m.model}>
														{m.model}
														{#if !m.known_pricing}<span class="text-[var(--muted)] ml-1" title="Model not in the pricing table — costed with a fallback rate">est.</span>{/if}
													</td>
													<td>{m.requests.toLocaleString()}</td>
													<td>{formatTokens(m.input_tokens)}</td>
													<td>{formatTokens(m.output_tokens)}</td>
													<td class="ink">{aiModelCost(m.cost_usd)}</td>
												</tr>
											{/each}
										</tbody>
									</table>
								</div>
							{/if}

							{#if aiUsage.recent?.length}
								<h3 class="sub">Recent calls</h3>
								<div class="tscroll">
									<table class="tbl">
										<thead><tr><th class="l">Time</th><th class="l">Feature</th><th class="l">Model</th><th>Tokens</th><th>Cost</th><th>Latency</th></tr></thead>
										<tbody>
											{#each aiUsage.recent as r}
												<tr>
													<td class="l whitespace-nowrap text-[var(--muted)]">{formatDateTimestamp(r.created_at)}</td>
													<td class="l">
														<span class="inline-flex items-center gap-1.5 {r.success ? '' : 'text-[var(--crit-ink)]'}">
															{#if !r.success}<AlertTriangle class="w-3.5 h-3.5 flex-shrink-0" />{/if}
															{aiFeatureLabel(r.feature)}
														</span>
														{#if !r.success && r.error}<span class="text-[var(--crit-ink)] ml-1" title={r.error}>: {r.error}</span>{/if}
													</td>
													<td class="l truncate max-w-48" title={r.model}>{r.model}</td>
													<td class="whitespace-nowrap">{formatTokens(r.input_tokens)} in, {formatTokens(r.output_tokens)} out</td>
													<td class="ink">{aiRecentCost(r.cost_usd)}</td>
													<td class="text-[var(--muted)]">{formatLatency(r.latency_ms)}</td>
												</tr>
											{/each}
										</tbody>
									</table>
								</div>
							{/if}

							<!-- Estimate disclaimer — inside {:else} so it only ever
							     disclaims figures that are actually on screen. -->
							<p class="note mt-3">
								Cost is estimated from recorded token counts at published rates
								as of {aiUsage.pricing?.as_of || 'unknown'}; these are not billed amounts.
								{#if aiUsage.pricing?.unknown_models?.length}
									Priced with a fallback rate (model not in the pricing table): {aiUsage.pricing.unknown_models.join(', ')}.
								{/if}
							</p>
						</div>
					{/if}
				</Section>
			{/if}

			<!-- Job Pipeline Dashboard -->
			{#if jobDashboard}
				<Section source="sched" icon={Layers} from="From the scheduler" title="Job pipeline, last 24 h" class="wide">
					<p class="lead">
						<b>{jobDashboard.active_count.toLocaleString()}</b> active now{#if jobStatusEntries.length}; in the last 24 h
							{#each jobStatusEntries as [status, count], i}{i ? (i === jobStatusEntries.length - 1 ? ' and ' : ', ') : ''}<b style="color: {status === 'failed' ? 'var(--crit-ink)' : 'var(--ink)'}">{count.toLocaleString()}</b> {jobTypeLabel(status).toLowerCase()}{/each}{/if}.
						{#if jobDashboard.failure_rate_7d > 0}
							<span style="color: var(--crit-ink)"><b style="color: inherit">{Number(jobDashboard.failure_rate_7d).toFixed(1)}%</b> failed over 7 days.</span>
						{/if}
					</p>
					<div class="two">
						{@render chart('Status', jobStatusAria, (el) => { jobStatusChartEl = el; return () => { jobStatusChartEl = null; }; }, 192,
							jobStatusEntries.length ? '' : 'No jobs in the last 24 h. Scheduled tasks and downloads fill this in.')}
						{@render chart('Jobs by hour', jobTimelineAria, (el) => { jobTimelineChartEl = el; return () => { jobTimelineChartEl = null; }; }, 192,
							jobDashboard.hourly_timeline?.length ? '' : 'No jobs by hour yet. Each job that runs adds to its hour.')}
					</div>
					{#if jobDashboard.type_distribution?.length || jobDashboard.avg_duration_by_type?.length}
						<div class="two">
							{#if jobDashboard.type_distribution?.length}
								<div>
									<h3 class="sub">By type, last 24 h</h3>
									<ul class="kv">
										{#each jobDashboard.type_distribution as td}
											<li><span>{jobTypeLabel(td.type)}</span><b>{td.count.toLocaleString()}</b></li>
										{/each}
									</ul>
								</div>
							{/if}
							{#if jobDashboard.avg_duration_by_type?.length}
								<div>
									<h3 class="sub">Average time, last 7 days</h3>
									<ul class="kv">
										{#each jobDashboard.avg_duration_by_type as ad}
											<li><span>{jobTypeLabel(ad.type)}</span><b>{formatDuration(ad.avg_seconds)}</b></li>
										{/each}
									</ul>
								</div>
							{/if}
						</div>
					{/if}
				</Section>
			{/if}

			<!-- Job Stats -->
			{#if data.job_stats.length}
				<Section source="sched" icon={History} from="From the scheduler" title="Job history">
					<ul class="kv">
						{#each data.job_stats as js}
							<li><span>{jobTypeLabel(js.type)}</span><span><b>{js.completed.toLocaleString()}</b> of {js.total.toLocaleString()} finished</span></li>
						{/each}
					</ul>
				</Section>
			{/if}

			<!-- Database & Backend -->
			{#if data.database || data.backend}
				<Section source="sys" icon={Database} from="From the server" title="Server">
					<ul class="kv">
						{#if data.database}
							<li><span>Database</span><b>{data.database.backend === 'postgresql' ? 'PostgreSQL' : 'SQLite'}</b></li>
							{#if data.database.file_size_bytes}<li><span>Database size</span><b>{formatSize(data.database.file_size_bytes)}</b></li>{/if}
							{#if data.database.wal_size_bytes}<li><span>WAL size</span><b>{formatSize(data.database.wal_size_bytes)}</b></li>{/if}
							{#if data.database.total_rows}<li><span>Total rows</span><b>{data.database.total_rows.toLocaleString()}</b></li>{/if}
						{/if}
						{#if data.backend}
							<li><span>Python</span><b>{data.backend.python_version}</b></li>
							<li><span>Process ID</span><b>{data.backend.pid}</b></li>
						{/if}
					</ul>
				</Section>
			{/if}

			<!-- Soulseek P2P -->
			{#if slsk}
				<Section source="slsk" icon={Share2} from="From Soulseek" title="Soulseek" href="/downloads">
					<div class="zrow">
						<span class="ic {slsk.connected ? 'good' : 'crit'}">{#if slsk.connected}<Wifi class="w-5 h-5" />{:else}<WifiOff class="w-5 h-5" />{/if}</span>
						<span class="tx">
							<b>{soulseekState(slsk)}{slsk.username ? ` as ${slsk.username}` : ''}</b>
							<span>Up {formatUptime(slsk.uptime_seconds)}, {plural(slsk.reconnects, 'reconnect')}; listening on port {slsk.listen_port || '—'}</span>
						</span>
					</div>
					<div class="zrow">
						<span class="ic acc"><Users class="w-5 h-5" /></span>
						<span class="tx"><b>{plural(slsk.peers, 'peer')} connected</b><span>{plural(slsk.active_searches, 'search', 'searches')} running</span></span>
					</div>
					<div class="zrow">
						<span class="ic acc"><ArrowUpDown class="w-5 h-5" /></span>
						<span class="tx">
							<b>{slsk.active_transfers} downloading, {slsk.queued_transfers} queued</b>
							<span>{formatSize(slsk.total_bytes_transferred)} transferred, {slsk.completed_transfers} done, {slsk.failed_transfers} failed{slsk.aggregate_speed > 0 ? `; ${formatSpeed(slsk.aggregate_speed)} now` : ''}</span>
						</span>
					</div>
					<div class="zrow">
						<span class="ic acc"><HardDrive class="w-5 h-5" /></span>
						<span class="tx"><b>Sharing {slsk.shared_files.toLocaleString()} files</b><span>In {plural(slsk.shared_folders, 'folder')}</span></span>
					</div>
					{#if slsk.uploads}
						<div class="zrow">
							<span class="ic acc"><ArrowUp class="w-5 h-5" /></span>
							<span class="tx">
								<b>{slsk.uploads.active} uploading, {slsk.uploads.queued} queued</b>
								<span>{formatSize(slsk.uploads.bytes_sent)} sent, {slsk.uploads.completed} done, {slsk.uploads.failed} failed{slsk.uploads.speed > 0 ? `; ${formatSpeed(slsk.uploads.speed)} now` : ''}</span>
							</span>
						</div>
					{/if}
				</Section>

				<Section source="slsk" icon={ShieldCheck} from="From Soulseek" title="Peer reputation"
					aside={slsk.reputation?.tracked_peers ? plural(slsk.reputation.tracked_peers, 'peer') : ''}>
					{#if slsk.reputation?.tracked_peers > 0}
						<ul class="peers">
							{#each (showAllPeers ? slsk.reputation.peers : slsk.reputation.peers.slice(0, 12)) as peer}
								{@const bad = peer.failures > peer.successes}
								<li>
									<span style="color: {bad ? 'var(--crit-ink)' : 'var(--good)'}">{#if bad}<ShieldAlert class="w-4 h-4" />{:else}<ShieldCheck class="w-4 h-4" />{/if}</span>
									<span class="t" title={peer.username}>{peer.username}</span>
									<span class="v">{peer.successes} good, <span style="color: {peer.failures ? 'var(--crit-ink)' : 'inherit'}">{peer.failures} failed</span></span>
								</li>
							{/each}
						</ul>
						{#if slsk.reputation.tracked_peers > 12}
							<button class="zlink w-full" onclick={() => showAllPeers = !showAllPeers}>
								{showAllPeers ? 'Show fewer' : `Show all ${slsk.reputation.tracked_peers}`}
							</button>
						{/if}
					{:else}
						<p class="empty">No peers rated yet. Each finished or failed download rates its peer.</p>
					{/if}
					<button class="act" onclick={resetReputation} disabled={resettingRep}>
						<RotateCcw class="w-4 h-4" /> Reset reputation
					</button>
				</Section>

				<!-- Soulseek History Charts -->
				<Section source="slsk" icon={TrendingUp} from="From Soulseek" title="Soulseek history" class="wide">
					{@render pills(P2P_PERIODS, historyHours, setHistoryHours, 'Soulseek history period')}
					{#if history?.length > 1}
						<div class="two">
							{@render chart('Peers and searches', peersAria, (el) => { peersChartEl = el; return () => { peersChartEl = null; }; })}
							{@render chart('Transfers', transfersAria, (el) => { transfersChartEl = el; return () => { transfersChartEl = null; }; })}
							{@render chart('Transfer speed', speedAria, (el) => { speedChartEl = el; return () => { speedChartEl = null; }; })}
							{@render chart('Bandwidth', bandwidthAria, (el) => { bandwidthChartEl = el; return () => { bandwidthChartEl = null; }; })}
						</div>
					{:else}
						<p class="empty">No history yet. Zonik records these figures every 5 minutes.</p>
					{/if}
				</Section>
			{/if}
		</div>
	{/if}
</div>

<style>
	.stats { max-width: 1120px; }
	.grid { display: grid; gap: 14px; grid-template-columns: minmax(0, 1fr); align-items: start; }
	@media (min-width: 1024px) {
		.grid { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); }
		.grid :global(.wide) { grid-column: 1 / -1; }
	}

	.lead { font-size: 15px; color: var(--ink-2); line-height: 1.45; margin: 0 0 6px; }
	.lead b { color: var(--ink); font-weight: 700; }
	.note { font-size: 12px; color: var(--muted); line-height: 1.45; margin: 0 0 6px; }
	.empty { font-size: 13px; color: var(--muted); line-height: 1.45; margin: 4px 0; }
	.sub { font-size: 13px; font-weight: 600; color: var(--ink); margin: 14px 0 6px; }
	.sub span { font-weight: 400; color: var(--muted); }
	.inl { text-decoration: underline; color: var(--ink); min-height: 44px; }
	code { font-size: 12px; }
	.dim { color: var(--muted); }

	.hl-list { margin: 8px 0 0; padding-left: 18px; list-style: disc; display: grid; gap: 4px 24px; }
	@media (min-width: 768px) { .hl-list { grid-template-columns: 1fr 1fr; } }
	.hl-list li { font-size: 13px; color: var(--ink-2); }
	.hl-list li::marker { color: color-mix(in srgb, var(--src) 70%, #fff); }

	/* Rows, after the dashboard. */
	.zrow { color: inherit; text-decoration: none; }
	a.zrow:hover .tx b { text-decoration: underline; text-underline-offset: 3px; }
	.tx { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 1px; }
	.tx b { font-size: 15px; font-weight: 600; color: var(--ink); }
	.tx > span { font-size: 13px; color: var(--muted); }
	.ic { width: 34px; height: 34px; border-radius: 10px; display: grid; place-items: center; flex: 0 0 auto; }
	.ic.good { color: var(--good); background: color-mix(in srgb, var(--good) 14%, transparent); }
	.ic.crit { color: var(--crit-ink); background: color-mix(in srgb, var(--crit) 22%, transparent); }
	.ic.acc { color: color-mix(in srgb, var(--src) 70%, #fff); background: color-mix(in srgb, var(--src) 18%, transparent); }
	.bar { display: block; height: 4px; border-radius: 2px; background: var(--surface-2); overflow: hidden; margin-top: 5px; }
	.bar i { display: block; height: 100%; background: color-mix(in srgb, var(--src) 80%, #fff); }

	/* Horizontal bars: label, track, value. Library ink for lossless and counts, grey for lossy. */
	.bars { display: flex; flex-direction: column; gap: 6px; }
	.hrow { display: grid; grid-template-columns: minmax(0, 7.5rem) minmax(0, 1fr) auto; align-items: center; gap: 10px; font-size: 13px; }
	.hl { color: var(--ink-2); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; text-align: right; }
	.ht { height: 14px; border-radius: 4px; background: var(--surface-2); overflow: hidden; }
	.ht i { display: block; height: 100%; border-radius: 4px; }
	.hv { min-width: 3.5rem; text-align: right; color: var(--ink); font-weight: 600; }
	.ll { background: color-mix(in srgb, var(--src) 80%, #fff); }
	.ly { background: #6f6d66; }
	.fbar { display: flex; gap: 2px; height: 8px; border-radius: 4px; overflow: hidden; background: var(--surface-2); margin: 4px 0 6px; }
	.fbar i { display: block; height: 100%; }
	.barl { display: flex; gap: 16px; font-size: 12px; color: var(--muted); margin: 0 0 10px; }
	.barl .v { color: var(--ink); font-weight: 600; }
	.key { display: inline-block; width: 8px; height: 8px; border-radius: 2px; margin-right: 6px; }

	.years { display: flex; align-items: flex-end; gap: 1px; height: 128px; touch-action: pan-y; cursor: crosshair; }
	.years span { flex: 1; min-height: 2px; border-radius: 2px 2px 0 0; background: color-mix(in srgb, var(--src) 80%, #fff); }
	.years span.on { background: var(--ink); }
	.yaxis { display: flex; justify-content: space-between; font-size: 12px; color: var(--muted); margin-top: 4px; }
	.readout { font-size: 13px; color: var(--ink-2); margin: 6px 0 0; min-height: 20px; }
	.readout b { color: var(--ink); }

	.rank { list-style: none; margin: 0; padding: 0; }
	.rank li { display: flex; align-items: center; gap: 10px; min-height: 40px; padding: 4px 0; border-top: 1px solid color-mix(in srgb, var(--src) 14%, var(--grid)); }
	.rank li:first-child { border-top: 0; }
	.rank .n { width: 20px; text-align: right; font-size: 12px; color: var(--muted); flex: 0 0 auto; }
	.rank .t { flex: 1; min-width: 0; font-size: 14px; color: var(--ink); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
	.rank .t small { display: block; font-size: 12px; color: var(--muted); overflow: hidden; text-overflow: ellipsis; }
	.rank .v { font-size: 13px; font-weight: 600; color: color-mix(in srgb, var(--src) 70%, #fff); white-space: nowrap; }

	.kv { list-style: none; margin: 0; padding: 0; }
	.kv li { display: flex; justify-content: space-between; gap: 12px; min-height: 36px; align-items: center; font-size: 13px; color: var(--ink-2);
		border-top: 1px solid color-mix(in srgb, var(--src) 14%, var(--grid)); }
	.kv li:first-child { border-top: 0; }
	.kv b { color: var(--ink); font-weight: 600; }

	.two { display: grid; gap: 16px; grid-template-columns: minmax(0, 1fr); margin-top: 8px; }
	@media (min-width: 768px) { .two { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); } }
	.chart { margin: 0; min-width: 0; }
	.chart figcaption { font-size: 13px; font-weight: 600; color: var(--ink); margin: 0 0 6px; }

	.pills { display: flex; flex-wrap: wrap; gap: 6px; margin: 0 0 8px; }
	.pill {
		min-height: 44px; padding: 0 14px; border-radius: 10px; font-size: 13px; font-weight: 600;
		color: var(--ink-2); background: var(--surface-2); border: 1px solid var(--grid);
	}
	.pill:hover { color: var(--ink); }
	.pill[aria-pressed='true'] {
		color: var(--ink); background: color-mix(in srgb, var(--src) 26%, var(--surface));
		border-color: color-mix(in srgb, var(--src) 70%, transparent);
	}
	@media (min-width: 768px) { .pill { min-height: 32px; padding: 0 12px; } }

	.disc { display: inline-flex; align-items: center; gap: 6px; min-height: 44px; font-size: 13px; font-weight: 600; color: color-mix(in srgb, var(--src) 70%, #fff); }
	.disc:hover { text-decoration: underline; }
	.act {
		display: inline-flex; align-items: center; gap: 6px; min-height: 44px; padding: 0 14px; margin-top: 8px; border-radius: 10px;
		font-size: 13px; font-weight: 600; color: var(--ink); background: var(--surface-2); border: 1px solid var(--grid);
	}
	.act:hover { background: var(--grid); }
	.act:disabled { color: var(--muted); }
	.ibtn { display: inline-grid; place-items: center; width: 44px; height: 44px; border-radius: 10px; color: var(--muted); }
	.ibtn:hover { color: var(--ink); background: var(--surface-2); }
	.ibtn.crit:hover { color: var(--crit-ink); }
	@media (min-width: 768px) { .ibtn { width: 34px; height: 34px; } }

	.facts { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px 16px; font-size: 12px; background: var(--surface-2); border-radius: 10px; padding: 10px 12px; margin: 0; }
	@media (min-width: 640px) { .facts { grid-template-columns: repeat(4, minmax(0, 1fr)); } }
	.facts dt { color: var(--muted); }
	.facts dd { color: var(--ink-2); margin: 0; }

	.tscroll { overflow-x: auto; }
	.tbl { width: 100%; font-size: 12px; border-collapse: collapse; }
	.tbl th { font-weight: 500; color: var(--muted); text-align: right; padding: 0 0 6px 10px; white-space: nowrap; }
	.tbl td { text-align: right; padding: 6px 0 6px 10px; color: var(--ink-2); border-top: 1px solid var(--grid); }
	.tbl .l { text-align: left; padding-left: 0; padding-right: 10px; }
	.tbl .ink { color: var(--ink); font-weight: 600; }

	.peers { list-style: none; margin: 0; padding: 0; display: grid; grid-template-columns: minmax(0, 1fr); column-gap: 16px; }
	@media (min-width: 640px) { .peers { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); } }
	.peers li { display: flex; align-items: center; gap: 8px; min-height: 36px; font-size: 13px; border-top: 1px solid color-mix(in srgb, var(--src) 14%, var(--grid)); }
	.peers .t { flex: 1; min-width: 0; color: var(--ink); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
	.peers .v { color: var(--muted); font-size: 12px; white-space: nowrap; }
</style>
