<script lang="ts">
  import '../app.css';
  import { navigating } from '$app/stores';
  import { updateNavigationProgress } from '$lib/dataProgress';
  import { notification } from '$lib/stores';
  import { onMount } from 'svelte';

  let mounted = false;
  onMount(() => {
    document.getElementById('profile-loading-header')?.remove();
    document.body.classList.remove('profile-loading');
    mounted = true;
  });
  $: if (mounted) updateNavigationProgress(!!$navigating);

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
