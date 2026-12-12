<script lang="ts">
  import { copyCommand, copyTPCommand } from '$lib/utils';
  import { page } from '$app/stores';
  import ValueControls from '$lib/ValueControls.svelte';
  import ResizableTable from '$lib/ResizableTable.svelte';
  import { updateData } from '$lib/dataProgress';
  import { compareNames, comparePositions, defaultTableSort, sortRows, type TableSort } from '$lib/tableSort';
  import { indexTickSources, tickSource } from '$lib/tickSources';
  import { colocatedBlockEntities, describeLocation, entryValue, handlerInPeriod, hasSampleView, isCapability, instanceTiming, instanceCallTicks, instanceCallsUrl,
    instanceTraceUrl, locationHandlerKey, locationHandlerLabel, mappedHandlerEntries, profileCommand, shortOperation,
    readMapPeriod, readMode, readTick, microseconds, tickOperation } from '$lib/profiling';
  import type { PageData } from './$types';
  import type { InstanceEntry } from '$lib/types';
  import { chunkTeleport, parseMapRects, inRects, isRectSelected, mapCell, matchesRegistryId } from '$lib/heatmap';

  export let data: PageData;

  const WINDOW_SIZE = 100;

  let query = '';
  let sort = defaultTableSort;
  $: period = data.profile.locations ? readMapPeriod($page.url.searchParams, 'tick') : 'tick';
  $: requestedMode = $page.url.searchParams.get('mode');
  $: hasAverage = !data.profile.locations || data.profile.ticks > 0;
  $: mode = hasAverage ? readMode(requestedMode === 'tick' && !hasHistory ? null : requestedMode, data.profile.peakMode)
    : requestedMode === 'peak' && hasPeaks ? 'peak' : 'tick';
  $: tick = readTick($page.url.searchParams.get('tick'), data.timelineTicks);
  $: basePath = $page.params.id ? `/p/${$page.params.id}` : '/p';

  $: work = $page.url.searchParams.get('work');
  $: sourceIndex = indexTickSources(data.profile);
  $: handlers = work ? data.profile.locations?.phases?.handlers.filter(candidate =>
    handlerInPeriod(candidate, period) && (work === '*' || locationHandlerKey(candidate) === work)) : undefined;
  $: groups = work && data.profile.locations ? mappedHandlerEntries(handlers ?? [], data.profile.ticks)
    : period === 'all' ? data.getAllEntries() : period === 'between' ? data.betweenEntries : data.entries;
  $: hasPeaks = groups.some(({ entries }) => entries.length > 0);
  $: hasHistory = !!data.profile.tickStarts?.elapsedNanos?.length
    || groups.some(({ entries }) => entries.some(entry => !!entry.tickHistory?.times.length));
  $: mapRects = parseMapRects($page.url.searchParams);
  $: mapDimension = $page.url.searchParams.get('dimension');
  $: mapSource = $page.url.searchParams.get('source');
  $: registryId = ($page.url.searchParams.get('registry') ?? '').trim().toLowerCase();
  $: needsColocated = data.profile.locations && groups.some(group =>
    group.entries.some(entry => isCapability(entry) && !entry.locationDetail));
  $: colocated = needsColocated ? colocatedBlockEntities(data.getAllEntries()) : undefined;
  $: filtered = groups.filter(group => !mapDimension || group.name === mapDimension).map(group => ({
    ...group,
    entries: group.entries.filter(entry => matchesRegistryId(entry, registryId) && (!mapSource || mapSource === 'all' || entry.source === mapSource)
      && (!mapRects.length || (entry.locationKind === 'chunk' ? isRectSelected(mapRects, mapCell(entry.position.x, entry.position.z, 16))
        : inRects(entry.position.x, entry.position.z, mapRects)))
      && (!mapRects.length || mode !== 'tick' || instanceTiming(entry, tick) !== undefined))
  }));

  $: describedGroups = filtered.map(({ name: dim, entries }) => ({ dim, entries: entries.map(entry => {
    const description = describeLocation(entry, colocated?.get(dim), false);
    const operation = !data.profile.locations && tickOperation(entry.locationKind);
    return { ...entry, ...description, details: operation ? [operation, ...description.details] : description.details };
  }) }));
  $: search = query.trim().toLowerCase();
  $: timedGroups = describedGroups.map(({ dim, entries }) => {
    const values = entries.map((entry) => ({ ...entry, rate: entryValue(entry, mode, tick) }));
    const rate = values.reduce((total, entry) => total + entry.rate, 0);
    const partial = mode === 'tick' && entries.some(entry => !entry.tickHistory);
    return { dim, rate, partial, entries: values };
  });
  $: dim_map = timedGroups.map(({ dim, rate, partial, entries }) => ({
    dim, rate, partial, enabled: true, offset: 0,
    entries: search ? entries.filter(entry => entry.type.toLowerCase().includes(search)
      || entry.title.toLowerCase().includes(search) || entry.details.some(value => value.toLowerCase().includes(search))) : entries
  }));

  function orderEntries<T extends InstanceEntry & { title: string }>(
    entries: T[], sort: TableSort, sourceLabel: (entry: T) => string
  ) {
    const { column, direction } = sort;
    if (column === 'name') return sortRows(entries, direction, (a, b) => compareNames(a.title, b.title));
    if (column === 'position') return sortRows(entries, direction, (a, b) => comparePositions(a.position, b.position));
    if (column === 'tickSource') {
      const labels = new Map(entries.map(entry => [entry, sourceLabel(entry)]));
      return sortRows(entries, direction, (a, b) => compareNames(labels.get(a)!, labels.get(b)!));
    }
    return sortRows(entries, direction, (a, b) => a.rate - b.rate);
  }

  function changeSort(next: TableSort) {
    sort = next;
    dim_map = dim_map.map(group => ({ ...group, offset: 0 }));
  }
</script>

{#if mapRects.length}
  <div class="flex flex-wrap items-center gap-3 py-2 text-sm text-neutral-300">
    <span>Map selection · {mapRects.length} {mapRects.length === 1 ? 'rectangle' : 'rectangles'} · {mapSource ?? 'all'}
      {data.profile.locations ? ` · ${period === 'all' ? 'all periods' : period === 'between' ? 'between-tick tasks' : 'server ticks'}` : ''}</span>
    {#if registryId}<span>Registry ID · {registryId}</span>{/if}
    {#if handlers?.length}<span>{work === '*' ? 'All recorded operations' : shortOperation(locationHandlerLabel(handlers[0]))}</span>{/if}
    <a class="text-blue-400" href={basePath}>Clear filter</a>
  </div>
{/if}

<div class="w-full flex flex-wrap gap-3 py-2">
  <ValueControls
    {mode} {tick} {hasAverage} {hasPeaks} hasTicks={hasHistory && data.timelineTicks > 0} lastTick={data.timelineTicks} tickStarts={data.profile.tickStarts}
    on:change={({ detail }) => updateData(() => { mode = detail.mode; tick = detail.tick; })}
  />
  <input
    on:input={(event) => {
      const input = event.currentTarget;
      const value = input.value;
      updateData(() => { if (input.value === value) query = value; });
    }}
    placeholder="Search entries..."
    class="min-w-0 flex-1 bg-neutral-900 focus:outline-none"
  />
</div>
<ResizableTable tableId="individual" {sort} on:sort={({ detail }) => changeSort(detail)}>
  {#each dim_map as { dim, rate, partial, enabled, entries, offset }}
    {@const ordered = orderEntries(entries, sort, (entry) => tickSource(sourceIndex, dim, entry, period, mode, tick, !!work))}
    {@const slice = ordered.slice(offset, offset + WINDOW_SIZE)}
    <tbody>
    <tr class="border-b h-min [&>*]:font-bold">
      <td><button type="button" class="text-left" aria-expanded={enabled} on:click={() => updateData(() => { enabled = !enabled; })}>
        <span>{enabled ? '-' : '+'} {dim}</span>
        <span>&mdash; {entries.length} entries</span>
      </button></td>
      <td colspan="3">
        {#if mode === 'peak'}Peak μs/t
        {:else if mode === 'tick'}{microseconds(rate)} μs · tick {tick}{partial ? ' · partial history' : ''}
        {:else}{microseconds(rate)} μs/t average{/if}
      </td>
    </tr>
    </tbody>
    <tbody hidden={!enabled}>
      {#if offset > 0}
        <tr><td colspan="4"><button type="button" aria-label="Previous entries" class="pl-4 text-blue-400" on:click={() => updateData(() => { offset -= WINDOW_SIZE; })}>&minus;</button></td></tr>
      {/if}
      {#each slice as entry}
        {@const { x, y, z } = entry.position}
        {@const isChunk = entry.locationKind === 'chunk'}
        {@const chunkX = Math.floor(x / 16)}
        {@const chunkZ = Math.floor(z / 16)}
        <tr class="border-b border-b-neutral-600">
          <td class="pl-4">
            <span>{entry.title}</span>
            {#if entry.details.length}<small class="block text-neutral-400" title={entry.details.join(' · ')}>{entry.details.join(' · ')}</small>{/if}
          </td>
          <td>
            {#if mode === 'tick' && !entry.tickHistory}—
            {:else}{microseconds(entry.rate)} {mode === 'tick' ? 'μs' : 'μs/t'}{/if}
            {#if mode === 'tick' && entry.tickHistory}
              {@const calls = instanceTiming(entry, tick)?.calls ?? 0}
              <small class="block text-neutral-400">{calls} {calls === 1 ? 'call' : 'calls'}</small>
            {/if}
          </td>
          <td>{tickSource(sourceIndex, dim, entry, period, mode, tick, !!work)}</td>
          <td>
            <div class="inline-block">
              {isChunk ? `Chunk ${chunkX}, ${chunkZ}` : `(${x}, ${y}, ${z})`}
            </div>

            <button
              type="button"
              class="text-blue-400"
              title={isChunk ? 'Copy teleport to chunk center at your current Y' : undefined}
              on:click={() => copyTPCommand(dim, isChunk ? chunkTeleport(chunkX, chunkZ)
                : data.profile.locations ? entry.position : entry.entityId ?? entry.position)}
            >
              Visit
            </button>
            {#if data.profile.locations ? hasSampleView(data.profile, data.diagnostics) : !data.profile.callTrace || instanceCallTicks(data.profile.callTrace, entry)}
              <a
                class="ml-3 text-blue-400"
                href={data.profile.callTrace
                  ? instanceCallsUrl(basePath, entry, mode, tick)
                  : instanceTraceUrl(basePath, dim, entry, mode, tick, data.profile.locations ? period : undefined, data.profile.locations ? work : null)}
              >{data.profile.callTrace ? 'Calls' : 'Stack trace'}</a>
            {/if}
            {#if !isChunk}<button
              type="button"
              class="ml-3 text-blue-400"
              on:click={() => copyCommand(profileCommand(dim, entry, data.profile.locations ? 'locations' : 'calls'))}
            >Profile</button>{/if}
          </td>
        </tr>
      {/each}
      {#if offset + WINDOW_SIZE < entries.length}
        <tr><td colspan="4"><button type="button" aria-label="Next entries" class="pl-4 text-blue-400" on:click={() => updateData(() => { offset += WINDOW_SIZE; })}>&plus;</button></td></tr>
      {/if}
    </tbody>
  {/each}
</ResizableTable>
