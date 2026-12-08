<script lang="ts">
  import type { DispatchAnchor, DispatchGroup, DispatchManager } from '$lib/types';
  import DevicePositions from './DevicePositions.svelte';

  export let rows: DispatchGroup[];
  export let managers: DispatchManager[];
  export let overflow = false;
  export let formatTime: (nanos: number) => string;
  export let showAnchor: (anchor: DispatchAnchor) => void;
  export let clearAnchor: () => void;

  let open = false;
  let selectedId: number | undefined;
  let expandedId: number | null = null;
  let subscriberRow: DispatchGroup | null = null;

  function groupByParent(rows: DispatchGroup[]) {
    const parents = new Map<number, DispatchGroup[]>();
    for (const row of [...rows].sort((a, b) => b.totalNanos - a.totalNanos)) {
      const operations = parents.get(row.id);
      if (operations) operations.push(row);
      else parents.set(row.id, [row]);
    }
    return [...parents.values()];
  }

  $: parents = open ? groupByParent(rows) : [];
  $: operations = parents.find(parent => parent[0].id === selectedId) ?? parents[0] ?? [];
  $: manager = managers.find(candidate => candidate.id === operations[0]?.id);
  $: if (subscriberRow && !operations.includes(subscriberRow)) subscriberRow = null;

  function serviceIds(rows: DispatchGroup[]) {
    const ids = new Map<string, Set<number>>();
    for (const row of rows) {
      const byType = ids.get(row.serviceType);
      if (byType) byType.add(row.serviceId);
      else ids.set(row.serviceType, new Set([row.serviceId]));
    }
    return ids;
  }
  $: idsByType = serviceIds(operations);
</script>

<details class="text-xs text-neutral-300" bind:open>
  <summary>Service invocations · entire recording</summary>
  {#if open}
    {#if overflow}<p>Group limit reached. Some invocations are omitted from this list.</p>{/if}
    {#if operations.length}
      <label class="my-1 flex items-center gap-2">Manager
        <select class="min-w-0 max-w-full rounded border border-neutral-700 bg-neutral-900 px-2 py-1"
          value={operations[0].id} on:change={(event) => { selectedId = Number(event.currentTarget.value); clearAnchor(); }}>
          {#each parents as [parent]}
            <option value={parent.id}>#{parent.id} {parent.type}</option>
          {/each}
        </select>
      </label>
      <div class="max-h-44 overflow-auto">
        {#each operations as row (JSON.stringify([row.id, row.serviceId, row.serviceType, row.operation]))}
          <div class="mb-1">
            <span class="break-all" title={row.serviceType}>{row.serviceType.split('.').pop()}{(idsByType.get(row.serviceType)?.size ?? 0) > 1 ? ` #${row.serviceId}` : ''}</span>
            <span class="break-all" title={row.operation}>{row.operation.split('#').pop()?.split('(', 1)[0]}</span>
            · {formatTime(row.totalNanos)} total · {formatTime(row.unresolvedNanos)} without a mapped location
            {#if row.subscribers}
              {@const snapshot = row.subscribers}
              · <button class="text-blue-300" aria-expanded={subscriberRow === row}
                on:click={() => subscriberRow = subscriberRow === row ? null : row}>
                Active subscribers at snapshot{snapshot.observedRecipients != null ? ` · ${snapshot.observedRecipients}` : ''}
                {snapshot.complete ? '' : ' · partial'}
              </button>
              {#if subscriberRow === row}
                {@const located = snapshot.devices.reduce((sum, device) => sum + device.recipients, 0)}
                {#if snapshot.devices.length}
                  <DevicePositions devices={snapshot.devices} {showAnchor} />
                {:else}
                  <p class="ml-3">{snapshot.complete && snapshot.observedRecipients === 0 ? 'No active subscribers' : 'No subscriber positions recorded'}</p>
                {/if}
                {#if snapshot.observedRecipients != null && snapshot.observedRecipients > located}
                  <p class="ml-3">{snapshot.observedRecipients - located} without coordinates</p>
                {/if}
              {/if}
            {/if}
          </div>
        {/each}
        {#if manager?.anchors.length}
          <button class="text-blue-300" aria-expanded={expandedId === manager.id}
            title="Positions observed across this manager’s service calls"
            on:click={() => expandedId = expandedId === manager?.id ? null : manager?.id ?? null}>
            {manager.anchors.length}{manager.anchorsTruncated ? '+' : ''} observed {manager.anchors.length === 1 && !manager.anchorsTruncated ? 'device' : 'devices'}
          </button>
          {#if expandedId === manager.id}
            <DevicePositions devices={manager.anchors} {showAnchor} />
          {/if}
        {:else if manager?.anchorsTruncated}
          <p>Observed device positions omitted</p>
        {/if}
      </div>
    {/if}
  {/if}
</details>
