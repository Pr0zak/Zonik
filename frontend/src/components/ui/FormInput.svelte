<script>
	import { inputClass } from '$lib/utils.js';

	// The one input style (utils.js inputClass), so forms built with this component and those
	// using the class directly look the same.
	let {
		type = 'text',
		placeholder = '',
		value = $bindable(''),
		error = false,
		class: className = '',
		...rest
	} = $props();

	const errorStyle = '!border-[var(--crit-ink)]';
</script>

<input
	{type}
	{placeholder}
	bind:value
	class="{inputClass} py-2 {error ? errorStyle : ''} {className}"
	aria-invalid={error || undefined}
	{...rest}
/>
