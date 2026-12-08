<script lang="ts">
  import type { DispatchAnchor, SubscriberDevice } from '$lib/types';
  import { copyTPCommand } from '$lib/utils';

  export let devices: (DispatchAnchor | SubscriberDevice)[];
  export let showAnchor: (anchor: DispatchAnchor) => void;
</script>

<ul class="ml-3 list-none">
  {#each devices as device}
    <li class="flex flex-wrap items-baseline gap-x-3">
      {#if 'label' in device}
        <span class="break-all">{device.label}{device.side ? ` · ${device.side}` : ''}{device.recipients > 1 ? ` · ${device.recipients} subscribers` : ''}</span>
      {/if}
      <button class="break-all text-left text-blue-300" title="Show on map" on:click={() => showAnchor(device)}>
        {device.dimension} · {device.x}, {device.y}, {device.z}
      </button>
      <button class="text-neutral-400 hover:text-white" on:click={() => copyTPCommand(device.dimension, device)}>Copy teleport command</button>
    </li>
  {/each}
</ul>
