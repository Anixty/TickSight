<script lang="ts">
  import ResizableTable from '$lib/ResizableTable.svelte';
  import { afterNavigate } from '$app/navigation';
  import { page } from '$app/stores';
  import type { Entry, Profile } from '$lib/types';
  import { compareNames, defaultTableSort, sortRows, type TableSort } from '$lib/tableSort';
  import { entryInMapRects, parseMapRects, matchesRegistryId } from '$lib/heatmap';
  import { mapAttributionLabel, handlerInPeriod, instanceTiming, locationHandlerKey, locationHandlerLabel, locationOperationLabel, mappedHandlerEntries,
    microseconds, readMapPeriod, readTick, tickOperation } from '$lib/profiling';
  import type { PageData } from './$types';

  export let data: PageData;

  function mapSelection(data: PageData, params: URLSearchParams) {
    if (!params.has('xz')) return;
    const rects = parseMapRects(params);
    const dimension = params.get('dimension') ?? '';
    const source = params.get('source') ?? 'all';
    const registryId = (params.get('registry') ?? '').trim().toLowerCase();
    const period = readMapPeriod(params, 'tick');
    const work = params.get('work');
    const handlers = work ? data.profile.locations?.phases?.handlers.filter(handler => handlerInPeriod(handler, period)
      && (work === '*' || locationHandlerKey(handler) === work)) ?? [] : [];
    const groups = work ? mappedHandlerEntries(handlers, data.profile.ticks, dimension)
      : period === 'all' ? data.getAllEntries() : period === 'between' ? data.betweenEntries : data.entries;
    const candidates = groups.find(group => group.name === dimension)?.entries ?? [];
    // Peak drilldowns carry the map selection's common peak tick.
    const perTick = params.get('mode') === 'tick' || params.get('mode') === 'peak';
    const tick = readTick(params.get('tick'), data.timelineTicks);
    const workLabel = work === '*' ? 'All recorded operations' : handlers[0] && locationHandlerLabel(handlers[0]);
    return { candidates, rects, dimension, source, registryId, period, perTick, tick, workLabel };
  }

  function getAggregateData(profile: Profile, selection: ReturnType<typeof mapSelection>) {
    const aggregateMap = new Map<string, { type: string; operation?: string; duration: number; count: number }>();
    function add(entry: Entry, duration: number) {
      const role = mapAttributionLabel(entry);
      const operation = entry.locationAttribution === 'host'
        ? [role, entry.locationDetail?.portKey && `Port type ${entry.locationDetail.portKey}`,
          entry.locationDetail?.item && `Associated item ${entry.locationDetail.item}`, entry.locationDetail?.component].filter(Boolean).join(' · ')
        : profile.locations ? role ?? locationOperationLabel(entry) : tickOperation(entry.locationKind);
      const key = operation ? `${operation}\0${entry.type}` : entry.type;
      const val = aggregateMap.get(key);
      if (val) { val.duration += duration; val.count++; }
      else aggregateMap.set(key, { type: entry.type, operation, duration, count: 1 });
    }
    if (selection) {
      for (const entry of selection.candidates) {
        if (selection.source !== 'all' && entry.source !== selection.source || !matchesRegistryId(entry, selection.registryId)
          || !entryInMapRects(entry, selection.rects)) continue;
        const value = selection.perTick ? instanceTiming(entry, selection.tick)?.time : entry.rate;
        if (value !== undefined) add(entry, value);
      }
    } else {
      for (const source of [profile.blocks, profile.entities]) {
        for (const rows of Object.values(source)) for (const entry of rows) add(entry, entry.rate * entry.ticks);
      }
    }
    return [...aggregateMap.values()].map(row => ({ ...row, averageTime: row.duration / row.count }));
  }

  type AggregateRow = ReturnType<typeof getAggregateData>[number];

  function compare(a: AggregateRow, b: AggregateRow, column: TableSort['column']) {
    if (column === 'name') return compareNames(a.type, b.type) || compareNames(a.operation ?? '', b.operation ?? '');
    if (column === 'averageTime') return a.averageTime - b.averageTime;
    return a.duration - b.duration;
  }

  let sort = defaultTableSort;
  let fromHeatmap = false;
  afterNavigate(({ from }) => { fromHeatmap = from?.route.id === '/p/[[id]]/heatmap'; });
  $: selection = mapSelection(data, $page.url.searchParams);
  $: unit = selection && !selection.perTick ? 'μs/t' : 'μs';
  $: rows = getAggregateData(data.profile, selection);
  $: total = rows.reduce((acc, { duration }) => acc + duration, 0);
  $: aggregates = sortRows(rows, sort.direction, (a, b) => compare(a, b, sort.column));
</script>

{#if selection}
  <div class="flex flex-wrap items-center gap-x-3 gap-y-1 py-2 text-sm text-neutral-300">
    <span>Map selection · {selection.dimension} · {selection.source} · {selection.rects.length} {selection.rects.length === 1 ? 'rectangle' : 'rectangles'}</span>
    {#if data.profile.locations}<span>{selection.period === 'all' ? 'All work' : selection.period === 'between' ? 'Between-tick tasks' : 'In server ticks'}</span>{/if}
    {#if selection.workLabel}<span>{selection.workLabel}</span>{/if}
    {#if selection.registryId}<span>Registry ID · {selection.registryId}</span>{/if}
    <span>{selection.perTick ? `Tick ${selection.tick}` : 'Average'} · Selection total {microseconds(total)} {unit}</span>
    {#if fromHeatmap}<button class="text-blue-400" on:click={() => history.back()}>Back to Heatmap</button>{/if}
    <a class="text-blue-400" href={$page.url.pathname}>Clear filter</a>
  </div>
  {#if !aggregates.length}<p class="py-1 text-sm text-neutral-400">No recorded entries in this selection.</p>{/if}
{/if}

<ResizableTable tableId="aggregated" {sort} on:sort={({ detail }) => (sort = detail)}>
  <tbody>
  {#each aggregates as { type, operation, duration, count, averageTime }}
    <tr>
      <td><span class="font-semibold">{type}</span> x{count}{#if operation}<small class="block text-neutral-400">{operation}</small>{/if}</td>
      <td>{microseconds(duration)} {unit}{total > 0 ? ` (${((100 * duration) / total).toFixed(1)}%)` : ''}</td>
      <td>{microseconds(averageTime)} {unit}</td>
    </tr>
  {/each}
  </tbody>
</ResizableTable>
