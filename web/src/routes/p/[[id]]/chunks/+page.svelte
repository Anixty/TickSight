<script lang="ts">
  import ResizableTable from '$lib/ResizableTable.svelte';
  import { notification } from '$lib/stores';
  import { copyTPCommand } from '$lib/utils';
  import { microseconds } from '$lib/profiling';
  import type { PageData } from '../$types';

  export let data: PageData;

  $: chunkMap = data.entries.map(({ name, entries, rate }) => {
    let chunkList: Map<
      string,
      {
        chunk: { x: number; z: number };
        rate: number;
      }
    > = new Map();
    for (let entry of entries) {
      let { x, z } = entry.position;
      const cx = Math.floor(x / 16), cz = Math.floor(z / 16);
      const key = `x${cx}z${cz}`;
      const listEntry = chunkList.get(key);
      if (listEntry) listEntry.rate += entry.rate;
      else chunkList.set(key, { chunk: { x: cx, z: cz }, rate: entry.rate });
    }
    const chunks = [...chunkList.values()].sort((a, b) => b.rate - a.rate);
    return { name, chunks, rate, enabled: true };
  });
</script>

<ResizableTable tableId="chunks">
  {#each chunkMap as { name, chunks, rate, enabled }}
    <tbody>
    <tr class="tbl">
      <td><button type="button" aria-expanded={enabled} class="text-left font-bold" on:click={() => (enabled = !enabled)}>
        {enabled ? '−' : '+'} {name} &mdash; {chunks.length} chunks</button></td>
      <td>{microseconds(rate)} μs/t average</td>
      <td></td>
    </tr>
    {#if enabled}
      {#each chunks as entry}
        {@const { x, z } = entry.chunk}
        {@const position = {
          x: x * 16 + 8,
          y: 128,
          z: z * 16 + 8
        }}
        <tr style="font-size: 1em; border-bottom: 1px solid #404040;">
          <td style="padding-left: 2em;">({x}, {z})</td>
          <td>{microseconds(entry.rate)} μs/t</td>
          <td>
            <button
              style="cursor: pointer; color: lightblue; display: inline-block;"
              on:click={(_) => copyTPCommand(name, position)}
            >
              Visit
            </button>
          </td>
        </tr>
      {/each}
    {/if}
    </tbody>
  {/each}
</ResizableTable>
