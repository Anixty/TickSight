<script lang="ts">
  import { createEventDispatcher, onMount, tick } from 'svelte';
  import ChevronUp from 'lucide-svelte/icons/chevron-up';
  import ChevronDown from 'lucide-svelte/icons/chevron-down';
  import { updateData, withDataProgress } from '$lib/dataProgress';
  import type { TableColumn, TableSort } from '$lib/tableSort';

  export let tableId: 'individual' | 'aggregated' | 'chunks';
  export let sort: TableSort;

  const dispatch = createEventDispatcher<{ sort: TableSort }>();
  const definitions = {
    individual: [
      { id: 'name', label: 'Name', min: 140, compact: 72, weight: 4 },
      { id: 'time', label: 'Time', min: 104, compact: 60, weight: 1.5 },
      { id: 'tickSource', label: 'Tick source', min: 114, compact: 54, weight: 2 },
      { id: 'position', label: 'Position', min: 134, compact: 64, weight: 1.5 },
      { id: 'actions', label: 'Actions', min: 156, compact: 78, weight: 2 }
    ],
    aggregated: [
      { id: 'name', label: 'Name', min: 140, compact: 96, weight: 2 },
      { id: 'time', label: 'Time spent', min: 120, compact: 72, weight: 1 },
      { id: 'averageTime', label: 'Avg. per object', min: 140, compact: 80, weight: 1 }
    ],
    chunks: [
      { id: 'chunk', label: 'Chunk', min: 128, compact: 76, weight: 5 },
      { id: 'time', label: 'Time', min: 120, compact: 60, weight: 3 },
      { id: 'position', label: 'Position', min: 148, compact: 72, weight: 2 },
      { id: 'actions', label: 'Actions', min: 76, compact: 66, weight: 1 }
    ]
  } satisfies Record<typeof tableId, { id: TableColumn | 'actions'; label: string; min: number; compact: number; weight: number }[]>;
  type ColumnWidths = Record<string, number>;
  type Sizing = { manual: ColumnWidths; automatic?: ColumnWidths };
  const maximum = 4096;
  let available = 0;
  let table: HTMLTableElement;
  let fitting = false;
  let sizing: Sizing = { manual: {} };
  let ready = false;
  let drag: { id: string; pointer: number; startX: number; startWidth: number; previous?: number } | undefined;
  $: columns = definitions[tableId];
  $: storageKey = `ticksight.tableWidths.${tableId}`;
  $: if (ready) sizing = loadSizing(storageKey);
  $: widths = layout(columns, sizing, available);
  $: tableWidth = widths.reduce((a, b) => a + b, 0);
  onMount(() => { ready = true; });

  function sortBy(column: TableColumn) {
    let direction: TableSort['direction'] = column === 'time' || column === 'averageTime' ? 'descending' : 'ascending';
    if (column === sort.column) direction = sort.direction === 'ascending' ? 'descending' : 'ascending';
    dispatch('sort', { column, direction });
  }

  function readWidths(value: unknown): ColumnWidths {
    return value && typeof value === 'object' && !Array.isArray(value)
      ? Object.fromEntries(Object.entries(value).filter(([, n]) => typeof n === 'number' && Number.isFinite(n)))
      : {};
  }

  function loadSizing(key: string): Sizing {
    try {
      const value: unknown = JSON.parse(localStorage.getItem(key) ?? '{}');
      if (value && typeof value === 'object' && 'manual' in value) {
        return { manual: readWidths(value.manual), automatic: 'automatic' in value ? readWidths(value.automatic) : undefined };
      }
      return { manual: readWidths(value) };
    } catch { return { manual: {} }; }
  }

  function layout(cols: typeof columns, { manual, automatic }: Sizing, space: number) {
    if (!automatic) {
      const free = Math.max(0, space - cols.reduce((sum, col) => sum + col.min, 0));
      const totalWeight = cols.reduce((sum, col) => sum + col.weight, 0);
      return cols.map(col => Math.max(col.min, Math.min(maximum, manual[col.id] ?? col.min + free * col.weight / totalWeight)));
    }

    const sizes = cols.map(col => Math.max(col.compact, Math.min(maximum, manual[col.id] ?? col.compact)));
    let remaining = Math.max(0, space - sizes.reduce((sum, width) => sum + width, 0));
    const weights = cols.map(col => manual[col.id] === undefined ? col.weight : 0);
    // Give each column room for its usual content before sharing space for wider values.
    const preferred = cols.map(col => Math.max(col.min, Math.min(automatic[col.id] ?? col.min, maximum, space * .55)));
    for (const targets of [cols.map(col => col.min), preferred]) {
      const needs = targets.map((target, i) => weights[i] ? Math.max(0, target - sizes[i]) : 0);
      const demand = needs.reduce((sum, width) => sum + width, 0);
      if (!demand || !remaining) continue;
      const share = Math.min(demand, remaining);
      needs.forEach((need, i) => { sizes[i] += share * need / demand; });
      remaining -= share;
    }
    const totalWeight = weights.reduce((sum, weight) => sum + weight, 0);
    return sizes.map((width, i) => Math.min(maximum, width + (totalWeight ? remaining * weights[i] / totalWeight : 0)));
  }

  function change(id: string, value: number | undefined) {
    const col = columns.find(col => col.id === id)!;
    const next = { ...sizing.manual };
    if (value == null) delete next[id];
    else next[id] = Math.min(maximum, Math.max(sizing.automatic ? col.compact : col.min, Math.round(value)));
    sizing = { ...sizing, manual: next };
  }

  function persist(id: string) {
    const current = loadSizing(storageKey);
    const width = sizing.manual[id];
    if (width == null) delete current.manual[id]; else current.manual[id] = width;
    storeSizing({ ...sizing, manual: current.manual });
  }

  function storeSizing(values: Sizing) {
    try {
      localStorage.setItem(storageKey, JSON.stringify(values));
    } catch { /* Resizing still works with storage disabled. */ }
  }

  async function autoFit() {
    if (fitting || drag) return;
    await withDataProgress(async () => {
      fitting = true;
      try {
        await tick();
        const cells = table.tHead!.rows[0].cells;
        const automatic = Object.fromEntries(columns.map((col, i) => [
          col.id, Math.ceil(cells[i].getBoundingClientRect().width)
        ]));
        sizing = { manual: {}, automatic };
        storeSizing(sizing);
      } finally {
        fitting = false;
      }
      await tick();
    });
  }

  function start(event: PointerEvent, i: number) {
    if (!event.isPrimary || event.button !== 0 || drag) return;
    const id = columns[i].id;
    drag = { id, pointer: event.pointerId, startX: event.clientX, startWidth: widths[i], previous: sizing.manual[id] };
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
    else if (event.key === 'Home') change(col.id, sizing.automatic ? col.compact : col.min);
    else if (event.key === 'Delete') change(col.id, undefined);
    else return;
    event.preventDefault(); event.stopPropagation(); persist(col.id);
    await tick();
    grip.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  }
</script>

<div class="flex items-center gap-2 pb-1">
  {#if $$slots.toolbar}
    <div class="min-w-0 flex-1 self-center"><slot name="toolbar" /></div>
  {/if}
  <button type="button" class="icon-button ml-auto shrink-0" title="Auto-fit columns" aria-label="Auto-fit columns" on:click={autoFit}>
    <svg xmlns="http://www.w3.org/2000/svg" width="18" height="18" viewBox="0 0 24 24" fill="none"
      stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
      <path d="m6 8-4 4 4 4m12-8 4 4-4 4M2 12h20" />
    </svg>
  </button>
</div>
<div class="table-scroll" bind:clientWidth={available}>
  <table bind:this={table} class:fitting style:width={fitting ? 'max-content' : `${tableWidth}px`}
    style:--first-column-width={`${widths[0]}px`}>
    <colgroup>{#each columns as col, i (col.id)}<col style:width={fitting ? null : `${widths[i]}px`} />{/each}</colgroup>
    <thead>
      <tr>
        {#each columns as col, i (col.id)}
          {@const id = col.id}
          <th scope="col" aria-sort={sort.column === id ? sort.direction : undefined}>
            {#if id === 'actions'}
              <span class="column-label">{col.label}</span>
            {:else}
              <button type="button" class="column-label sort-header" on:click={() => updateData(() => sortBy(id))}>
                {col.label}
                {#if sort.column === id}
                  <svelte:component this={sort.direction === 'ascending' ? ChevronUp : ChevronDown}
                    size={14} class="shrink-0 text-blue-300" aria-hidden="true" />
                {/if}
              </button>
            {/if}
            <!-- A focusable ARIA separator represents an adjustable column boundary. -->
            <!-- svelte-ignore a11y-no-noninteractive-tabindex a11y-no-noninteractive-element-interactions -->
            <span class="resize" role="separator" tabindex="0" aria-orientation="vertical"
              aria-label={`Resize ${col.label} column`} aria-valuemin={sizing.automatic ? col.compact : col.min} aria-valuemax={maximum} aria-valuenow={Math.round(widths[i])}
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
  table { table-layout: fixed; border-collapse: collapse; --cell-gutter: .5rem; --resize-width: 16px; }
  table.fitting { table-layout: auto; }
  .fitting .column-label { width: max-content; }
  .fitting :global(td[colspan]) { display: none; }
  th { position: relative; text-align: left; padding: 0; border-bottom: 1px solid #525252; }
  .column-label { display: flex; align-items: center; gap: .25rem; width: 100%; padding: .2rem var(--resize-width) .2rem var(--cell-gutter); text-align: left; overflow-wrap: anywhere; }
  .sort-header:hover, .sort-header:focus-visible { background: #262626; }
  table :global(tbody tr) { border-bottom: 1px solid #404040; }
  table :global(tbody tr:hover) { background-color: rgba(255, 255, 255, .045); }
  table :global(td) { padding: .2rem var(--cell-gutter); overflow-wrap: anywhere; vertical-align: top; }
  table :global(.table-section) { border-bottom-color: #737373; font-weight: 700; }
  table :global(.table-section-content) { display: grid; grid-template-columns: minmax(0, var(--first-column-width)) minmax(0, 1fr); align-items: baseline; }
  table :global(.table-section-content > :first-child) { justify-self: start; padding-inline-end: calc(2 * var(--cell-gutter)); }
  table :global(.table-section button) { text-align: left; }
  table :global(.table-group-entries td:first-child) { padding-inline-start: clamp(.5rem, 2vw, 1rem); }
  table :global(.table-actions) { display: flex; flex-wrap: wrap; align-items: baseline; gap: .25rem .75rem; text-align: left; color: #add8e6; }
  table :global(.table-actions :is(a, button):hover) { text-decoration: underline; }
  .resize { position: absolute; inset: 0 0 0 auto; width: var(--resize-width); cursor: col-resize; touch-action: none; user-select: none; }
  .resize::after { content: ''; position: absolute; inset: 20% 3px 20% auto; width: 2px; background: #525252; }
  .resize:hover::after, .resize:focus-visible::after { background: #93c5fd; }
  @media (max-width: 640px) {
    table { --cell-gutter: .35rem; --resize-width: 10px; font-size: .75rem; }
    .column-label { gap: .125rem; }
    .column-label :global(svg) { width: 10px; height: 10px; }
    table :global(.table-section-content) { display: flex; flex-wrap: wrap; column-gap: .75rem; }
    table :global(.table-section-content > :first-child) { padding-inline-end: 0; }
  }
</style>
