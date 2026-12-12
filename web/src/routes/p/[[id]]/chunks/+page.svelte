<script lang="ts">
  import ResizableTable from '$lib/ResizableTable.svelte';
  import { updateData } from '$lib/dataProgress';
  import { comparePositions, defaultTableSort, sortRows } from '$lib/tableSort';
  import { chunkTeleport } from '$lib/heatmap';
  import { copyTPCommand } from '$lib/utils';
  import { microseconds } from '$lib/profiling';
  import type { PageData } from '../$types';

  export let data: PageData;

  let sort = defaultTableSort;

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
    return { name, chunks: [...chunkList.values()], rate, enabled: true };
  });
</script>

<ResizableTable tableId="chunks" {sort} on:sort={({ detail }) => (sort = detail)}>
  {#each chunkMap as { name, chunks, rate, enabled }}
    <tbody>
    <tr class="tbl">
      <td><button type="button" aria-expanded={enabled} class="text-left font-bold" on:click={() => updateData(() => { enabled = !enabled; })}>
        {enabled ? '−' : '+'} {name} &mdash; {chunks.length} chunks</button></td>
      <td>{microseconds(rate)} μs/t average</td>
      <td></td>
    </tr>
    {#if enabled}
      {#each sortRows(chunks, sort.direction, (a, b) => sort.column === 'time'
        ? a.rate - b.rate : comparePositions(a.chunk, b.chunk)) as entry}
        {@const { x, z } = entry.chunk}
        {@const destination = chunkTeleport(x, z)}
        <tr style="font-size: 1em; border-bottom: 1px solid #404040;">
          <td style="padding-left: 2em;">({x}, {z})</td>
          <td>{microseconds(entry.rate)} μs/t</td>
          <td>
            <span>({destination.x}, {destination.y}, {destination.z})</span>
            <button
              style="cursor: pointer; color: lightblue; display: inline-block;"
              title="Copy teleport to chunk center at your current Y"
              on:click={() => copyTPCommand(name, destination)}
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
