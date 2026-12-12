<script lang="ts">
  import { createEventDispatcher, onMount, tick } from 'svelte';
  import ChevronUp from 'lucide-svelte/icons/chevron-up';
  import ChevronDown from 'lucide-svelte/icons/chevron-down';
  import { updateData } from '$lib/dataProgress';
  import type { TableColumn, TableSort } from '$lib/tableSort';

  export let tableId: 'individual' | 'aggregated' | 'chunks';
  export let sort: TableSort;

  const dispatch = createEventDispatcher<{ sort: TableSort }>();
  const definitions = {
    individual: [
      { id: 'name', label: 'Name', min: 140, weight: 4 },
      { id: 'time', label: 'Time', min: 104, weight: 1.5 },
      { id: 'tickSource', label: 'Tick source', min: 114, weight: 2 },
      { id: 'position', label: 'Position', min: 134, weight: 2.5 }
    ],
    aggregated: [
      { id: 'name', label: 'Name', min: 140, weight: 2 },
      { id: 'time', label: 'Time spent', min: 120, weight: 1 },
      { id: 'averageTime', label: 'Avg. per object', min: 140, weight: 1 }
    ],
    chunks: [
      { id: 'chunk', label: 'Chunk', min: 128, weight: 5 },
      { id: 'time', label: 'Time', min: 120, weight: 3 },
      { id: 'position', label: 'Position', min: 148, weight: 2 }
    ]
  } satisfies Record<typeof tableId, { id: TableColumn; label: string; min: number; weight: number }[]>;
  const maximum = 4096;
  let available = 0;
  let saved: Record<string, number> = {};
  let ready = false;
  let drag: { id: string; pointer: number; startX: number; startWidth: number; previous?: number } | undefined;
  $: columns = definitions[tableId];
  $: storageKey = `ticksight.tableWidths.${tableId}`;
  $: if (ready) saved = loadWidths(storageKey);
  $: widths = layout(columns, saved, available);
  $: tableWidth = widths.reduce((a, b) => a + b, 0);
  onMount(() => { ready = true; });

  function sortBy(column: TableColumn) {
    let direction: TableSort['direction'] = column === 'time' || column === 'averageTime' ? 'descending' : 'ascending';
    if (column === sort.column) direction = sort.direction === 'ascending' ? 'descending' : 'ascending';
    dispatch('sort', { column, direction });
  }

  function loadWidths(key: string): Record<string, number> {
    try {
      const value: unknown = JSON.parse(localStorage.getItem(key) ?? '{}');
      return value && typeof value === 'object' && !Array.isArray(value)
        ? Object.fromEntries(Object.entries(value).filter(([, n]) => typeof n === 'number' && Number.isFinite(n)))
        : {};
    } catch { return {}; }
  }

  function layout(cols: typeof columns, values: Record<string, number>, space: number) {
    const free = Math.max(0, space - cols.reduce((sum, col) => sum + col.min, 0));
    const weight = cols.reduce((sum, col) => sum + col.weight, 0);
    return cols.map(col => Math.max(col.min, Math.min(maximum, values[col.id] ?? col.min + free * col.weight / weight)));
  }

  function change(id: string, value: number | undefined) {
    const next = { ...saved };
    if (value == null) delete next[id];
    else next[id] = Math.min(maximum, Math.max(columns.find(col => col.id === id)!.min, Math.round(value)));
    saved = next;
  }

  function persist(id: string) {
    try {
      const current = loadWidths(storageKey);
      if (saved[id] == null) delete current[id]; else current[id] = saved[id];
      localStorage.setItem(storageKey, JSON.stringify(current));
    } catch { /* Resizing still works with storage disabled. */ }
  }

  function start(event: PointerEvent, i: number) {
    if (!event.isPrimary || event.button !== 0 || drag) return;
    const id = columns[i].id;
    drag = { id, pointer: event.pointerId, startX: event.clientX, startWidth: widths[i], previous: saved[id] };
    (event.currentTarget as HTMLElement).setPointerCapture(event.pointerId);
    event.preventDefault();
  }
  function move(event: PointerEvent) {
    if (drag?.pointer === event.pointerId) change(drag.id, drag.startWidth + event.clientX - drag.startX);
  }
  function finish(event: PointerEvent, cancelled = false) {
    if (!drag || drag.pointer !== event.pointerId) return;
    if (cancelled) change(drag.id, drag.previous); else persist(drag.id);
    drag = undefined;
  }
  function reset(id: string) { change(id, undefined); persist(id); }
  async function keydown(event: KeyboardEvent, i: number) {
    const grip = event.currentTarget as HTMLElement;
    const col = columns[i], step = event.shiftKey ? 64 : 16;
    if (event.key === 'ArrowLeft') change(col.id, widths[i] - step);
    else if (event.key === 'ArrowRight') change(col.id, widths[i] + step);
    else if (event.key === 'Home') change(col.id, col.min);
    else if (event.key === 'Delete') change(col.id, undefined);
    else return;
    event.preventDefault(); event.stopPropagation(); persist(col.id);
    await tick();
    grip.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  }
</script>

<div class="table-scroll" bind:clientWidth={available}>
  <table style:width={`${tableWidth}px`}>
    <colgroup>{#each columns as col, i (col.id)}<col style:width={`${widths[i]}px`} />{/each}</colgroup>
    <thead>
      <tr>
        {#each columns as col, i (col.id)}
          <th scope="col" aria-sort={sort.column === col.id ? sort.direction : undefined}>
            <button type="button" class="sort-header" on:click={() => updateData(() => sortBy(col.id))}>
              {col.label}
              {#if sort.column === col.id}
                <svelte:component this={sort.direction === 'ascending' ? ChevronUp : ChevronDown}
                  size={14} class="shrink-0 text-blue-300" aria-hidden="true" />
              {/if}
            </button>
            <!-- A focusable ARIA separator represents an adjustable column boundary. -->
            <!-- svelte-ignore a11y-no-noninteractive-tabindex a11y-no-noninteractive-element-interactions -->
            <span class="resize" role="separator" tabindex="0" aria-orientation="vertical"
              aria-label={`Resize ${col.label} column`} aria-valuemin={col.min} aria-valuemax={maximum} aria-valuenow={Math.round(widths[i])}
              aria-valuetext={`${Math.round(widths[i])} pixels`}
              title="Drag or use arrow keys to resize. Double-click or press Delete to reset."
              on:pointerdown|stopPropagation={event => start(event, i)} on:pointermove={move}
              on:pointerup={event => finish(event)} on:pointercancel={event => finish(event, true)}
              on:lostpointercapture={event => finish(event, true)} on:click|stopPropagation
              on:dblclick|stopPropagation={() => reset(col.id)} on:keydown={event => keydown(event, i)}></span>
          </th>
        {/each}
      </tr>
    </thead>
    <slot />
  </table>
</div>

<style>
  .table-scroll { width: 100%; min-width: 0; max-width: 100%; overflow-x: auto; }
  table { table-layout: fixed; border-collapse: collapse; }
  th { position: relative; text-align: left; padding: 0; border-bottom: 1px solid #525252; }
  .sort-header { display: flex; align-items: center; gap: .25rem; width: calc(100% - 16px); padding: .2rem .25rem; text-align: left; }
  .sort-header:hover, .sort-header:focus-visible { background: #262626; }
  table :global(td) { overflow-wrap: anywhere; vertical-align: top; }
  .resize { position: absolute; inset: 0 0 0 auto; width: 16px; cursor: col-resize; touch-action: none; user-select: none; }
  .resize::after { content: ''; position: absolute; inset: 20% 3px 20% auto; width: 2px; background: #525252; }
  .resize:hover::after, .resize:focus-visible::after { background: #93c5fd; }
</style>
