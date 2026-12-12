<script lang="ts">
  import '../app.css';
  import { navigating } from '$app/stores';
  import { dataPending } from '$lib/dataProgress';
  import { notification } from '$lib/stores';
  import { onMount } from 'svelte';

  let indicator: HTMLElement | null = null;
  let hideProgress: ReturnType<typeof setTimeout>;
  onMount(() => {
    indicator = document.getElementById('data-progress');
    return () => clearTimeout(hideProgress);
  });

  $: if (indicator) {
    clearTimeout(hideProgress);
    if ($navigating || $dataPending) indicator.hidden = false;
    else hideProgress = setTimeout(() => { if (indicator) indicator.hidden = true; }, 150);
  }

  $: if ($notification) {
    setTimeout(() => ($notification = ''), 2000);
  }
</script>

<slot />

{#if $notification}
  <div class="fixed right-10 bottom-10 bg-gray-700/50 w-96 p-2 rounded-lg backdrop-blur-md">
    {$notification}
  </div>
{/if}
