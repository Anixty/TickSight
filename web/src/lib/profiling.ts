import type { MapSource } from './heatmap';
import type { CallTrace, Diagnostics, Entry, InstanceEntry, LocationCoverage, LocationHandler, Profile, TickHistory, TickTiming, Trace } from './types';

export type MapPeriod = 'all' | 'tick' | 'between';

export function hasSampleView(profile: Profile, diagnostics: Diagnostics) {
  if (profile.callTrace || !profile.traces) return false;
  return !profile.locations || profile.traces.count > 0 || (diagnostics.recording?.samplingIntervalNanos ?? 0) > 0;
}

export function readMapPeriod(params: URLSearchParams, fallback: MapPeriod = 'all'): MapPeriod {
  const value = params.get('period');
  if (value === 'all' || value === 'tick' || value === 'between') return value;
  return params.get('between') === '1' ? 'between' : fallback;
}

export interface EntryGroup {
  name: string;
  rate: number;
  entries: InstanceEntry[];
}

export function summarizeLocationCoverage(covers: readonly (readonly LocationCoverage[])[], tick: number, completeOnly = false) {
  const sum = { count: 0, partial: 0, elapsed: 0, exact: 0, chunk: 0, world: 0, unknown: 0, outside: 0, caller: 0, host: 0, context: 0 };
  for (const windows of covers) for (const row of windows) {
    if (tick && row.tick !== tick) continue;
    if (row.partial) {
      sum.partial++;
      if (completeOnly) continue;
    }
    sum.count++;
    sum.elapsed += row.elapsedNanos;
    sum.exact += row.exactNanos;
    sum.chunk += row.chunkNanos;
    sum.world += row.worldNanos;
    sum.unknown += row.unknownNanos;
    sum.caller += row.callerNanos ?? 0;
    sum.host += row.hostNanos ?? 0;
    sum.context += row.contextNanos ?? 0;
    sum.outside += row.outsideNanos;
  }
  // A mapped source or host is still counted under the target's world/unknown coverage.
  return { ...sum, mapped: sum.exact + sum.chunk + sum.caller + sum.host, unmapped: sum.world + sum.unknown - sum.caller - sum.host };
}

export function locationEntryKey(entry: Entry, source: InstanceEntry['source']) {
  const { x, y, z } = entry.position;
  const detail = entry.locationDetail;
  return JSON.stringify([source, entry.type, entry.locationKind, entry.locationAttribution, entry.locationTargetDimension,
    entry.entityId, entry.entityUuid, x, y, z,
    detail ? [detail.api, detail.side, detail.block, detail.blockEntity, detail.entity, detail.component, detail.item, detail.portKey] : null]);
}

const locationKey = ({ x, y, z }: Entry['position']) => `${x},${y},${z}`;
export const isCapability = (entry: Entry) => entry.locationKind === 'capability' || entry.locationKind === 'entity_capability';
export const locationOperationLabel = (entry: Entry) => entry.locationKind === 'inventory' ? 'Inventory operation' : undefined;
export function tickOperation(kind?: string) {
  switch (kind) {
    case 'block_entity': return 'Block entity';
    case 'entity': return 'Entity';
    case 'scheduled_block': return 'Scheduled block';
    case 'scheduled_fluid': return 'Scheduled fluid';
    default: return undefined;
  }
}
const micros = new Intl.NumberFormat(undefined, { maximumFractionDigits: 3 });
export const microseconds = (nanos: number) => micros.format(nanos / 1000);
const noLocationDetails: readonly string[] = [];

/** An independent observation at the same exact coordinates is context only. */
export function colocatedBlockEntities(groups: EntryGroup[]) {
  const byDimension = new Map<string, Map<string, string | null>>();
  for (const { name, entries } of groups) {
    if (!entries.some(entry => isCapability(entry) && !entry.locationDetail)) continue;
    const observations = new Map<string, string | null>();
    for (const entry of entries) {
      if (entry.source !== 'blocks' || entry.locationKind !== 'block_entity' || !entry.type.includes(':')) continue;
      const key = locationKey(entry.position);
      observations.set(key, !observations.has(key) || observations.get(key) === entry.type ? entry.type : null);
    }
    byDimension.set(name, observations);
  }
  return byDimension;
}

export function mapAttributionLabel(entry: Entry) {
  if (entry.locationAttribution === 'host') {
    if (entry.locationKind === 'dispatched_entity') return 'Entity processed by callback';
    if (entry.locationKind === 'positioned_node') return 'Network node in this iteration';
    if (entry.locationKind === 'prepared_transfer_source') return 'Node that prepared this transfer';
    if (entry.locationKind === 'sided_state_source') return entry.locationDetail?.side
      ? `Component state · Side ${entry.locationDetail.side}` : 'Component state';
    if (entry.locationKind === 'block_member_host') return 'Device handler';
    const role = entry.locationKind === 'registry_port_host' ? 'Network port' : 'Face-slot host';
    return entry.locationDetail?.side ? `${role} · Side ${entry.locationDetail.side}` : role;
  }
  if (entry.locationAttribution !== 'caller') return;
  return entry.locationTargetDimension ? `Call source (target dimension ${entry.locationTargetDimension})` : 'Call source';
}

export function describeLocation(entry: Entry, others?: Map<string, string | null>, showPhase = true) {
  const work = [
    mapAttributionLabel(entry),
    !isCapability(entry) && entry.locationDetail?.block && entry.locationDetail.block !== entry.type && `Block ${entry.locationDetail.block}`,
    entry.locationKind === 'registry_port_host' && entry.locationDetail?.portKey && `Port type ${entry.locationDetail.portKey}`,
    entry.locationAttribution === 'host' && entry.locationDetail?.item && `Associated item ${entry.locationDetail.item}`,
    entry.locationAttribution === 'host' && entry.locationDetail?.component && `Component ${entry.locationDetail.component}`,
    locationOperationLabel(entry),
    entry.locationOperation,
    entry.locationHandler,
    showPhase && entry.locationPhase && locationPhaseLabel(entry.locationPhase)
  ].filter((value): value is string => !!value);
  if (!isCapability(entry) || entry.locationAttribution) return { title: entry.type, details: work.length ? work : noLocationDetails };
  const detail = entry.locationDetail;
  const nearby = !detail && entry.locationKind === 'capability' ? others?.get(locationKey(entry.position)) : null;
  const details = [
    detail?.side && `Side ${detail.side}`,
    detail?.block && `Lookup block ${detail.block}`,
    detail?.blockEntity && `Lookup block entity ${detail.blockEntity}`,
    detail?.entity && `Lookup entity ${detail.entity}`,
    nearby && `Also recorded here ${nearby}`
  ].filter((value): value is string => !!value);
  const title = detail?.api ?? (entry.type === 'Shared handler' ? entry.type
    : entry.locationKind === 'entity_capability' ? 'Entity capability lookup' : 'Capability lookup');
  return { title, details: work.length ? [...details, ...work] : details };
}

export const locationPhaseLabel = (phase: string) => phase.toLowerCase().replaceAll('_', ' ');
export const locationHandlerKey = ({ phase, name, resolved, betweenTicks, dispatchRoot }: LocationHandler) =>
  JSON.stringify(dispatchRoot ? [phase, name ?? null, resolved, betweenTicks, dispatchRoot]
    : betweenTicks == null ? [phase, name ?? null, resolved] : [phase, name ?? null, resolved, betweenTicks]);
export const locationHandlerLabel = ({ phase, name, dispatchRoot }: LocationHandler) =>
  (name ?? locationPhaseLabel(phase)) + (dispatchRoot ? ` · via ${shortOperation(dispatchRoot)}` : '');
export const handlerWindow = ({ phase, betweenTicks }: LocationHandler) => betweenTicks ?? (phase === 'BETWEEN_TASKS' ? true : undefined);
export const handlerWindowLabel = (handler: LocationHandler) =>
  handlerWindow(handler) === true ? 'Between ticks' : handlerWindow(handler) === false ? 'Server tick' : 'Period unknown';
export const handlerInPeriod = (handler: LocationHandler, period: MapPeriod) =>
  period === 'all' || handlerWindow(handler) === (period === 'between');

export function shortOperation(value: string) {
  const separator = value.indexOf('#');
  if (separator < 0) return value;
  const owner = value.slice(0, separator);
  const member = value.slice(separator + 1).split('(', 1)[0];
  return `${owner.slice(owner.lastIndexOf('.') + 1)}#${member}`;
}

export function mappedHandlerEntries(handlers: readonly LocationHandler[], ticks: number, dimensionFilter?: string): EntryGroup[] {
  const groups = new Map<string, EntryGroup>();
  for (const handler of handlers) {
    const workKey = locationHandlerKey(handler);
    for (const { dimension, operation, entry } of handler.locations) {
      if (dimensionFilter !== undefined && dimension !== dimensionFilter) continue;
      let group = groups.get(dimension);
      if (!group) {
        group = { name: dimension, rate: 0, entries: [] };
        groups.set(dimension, group);
      }
      const rate = ticks > 0 ? entry.rate * entry.ticks / ticks : 0;
      group.rate += rate;
      group.entries.push({ ...entry, rate, index: group.entries.length, source: entry.entityId == null ? 'blocks' : 'entities',
        locationOperation: operation ?? undefined, locationHandler: handler.name ?? undefined, locationPhase: handler.phase,
        locationWorkKey: workKey });
    }
  }
  return [...groups.values()];
}

// Stock location histories are dense or strictly increasing. Only imported sparse
// histories with a repeated or out-of-order tick need a new array.
function mergeSamples(a?: Trace | null, b?: Trace | null): Trace | undefined {
  if (!a?.count) return b ?? undefined;
  if (!b?.count) return a;
  const same = a.className === b.className && a.methodName === b.methodName;
  // Keep distinct observed roots as siblings. An empty class name marks the synthetic root.
  const branches = (tree: Trace) => same || (!tree.className && tree.methodName === 'Samples') ? tree.children : [tree];
  const children = new Map<string, Trace>();
  for (const tree of [a, b]) for (const child of branches(tree)) {
    const key = JSON.stringify([child.className, child.methodName]);
    children.set(key, mergeSamples(children.get(key), child)!);
  }
  return { className: same ? a.className : '', methodName: same ? a.methodName : 'Samples',
    count: a.count + b.count, children: [...children.values()] };
}

const canonicalHistories = new WeakMap<TickHistory, TickHistory>();
function locationHistory(history: TickHistory): TickHistory {
  const ticks = history.ticks;
  if (!ticks || ticks.length < 2) return history;
  const cached = canonicalHistories.get(history);
  if (cached) return cached;
  if (ticks.every((tick, i) => i === 0 || tick > ticks[i - 1])) {
    canonicalHistories.set(history, history);
    return history;
  }
  const sums = new Map<number, { time: number; calls: number; trace?: Trace }>();
  for (let i = 0; i < history.times.length; i++) {
    const tick = ticks[i] ?? history.firstTick + i;
    const count = history.calls?.[i] ?? 1;
    const sum = sums.get(tick);
    if (sum) {
      sum.time += history.times[i]; sum.calls += count;
      sum.trace = mergeSamples(sum.trace, history.traces?.[i]);
    } else sums.set(tick, { time: history.times[i], calls: count, trace: history.traces?.[i] ?? undefined });
  }
  const ordered = [...sums.keys()].sort((a, b) => a - b);
  const calls: Record<number, number> = {};
  const traces: Record<number, Trace> = {};
  const times = ordered.map((tick, slot) => {
    const sum = sums.get(tick)!;
    if (sum.calls !== 1) calls[slot] = sum.calls;
    if (sum.trace?.count) traces[slot] = sum.trace;
    return sum.time;
  });
  const fixed = { firstTick: ordered[0] ?? history.firstTick, ticks: ordered, times, calls, traces };
  canonicalHistories.set(history, fixed);
  canonicalHistories.set(fixed, fixed);
  return fixed;
}

/** Normalize imported location rows before any view indexes their original rates or peaks. */
export function normalizeLocationHistories(profile: Profile) {
  const locations = profile.locations;
  if (!locations) return;
  function normalize(entry: Entry) {
    const original = entry.tickHistory;
    if (!original?.ticks) return;
    const history = locationHistory(original);
    if (history === original) return;
    entry.tickHistory = history;
    entry.ticks = history.times.length;
    entry.rate = entry.ticks ? history.times.reduce((total, value) => total + value, 0) / entry.ticks : 0;
    entry.peak = history.times.reduce((peak, value) => Math.max(peak, value), 0);
  }
  for (const groups of [profile.blocks, profile.entities, locations.betweenBlocks, locations.betweenEntities]) {
    for (const rows of Object.values(groups)) for (const row of rows) normalize(row);
  }
  for (const handler of locations.phases?.handlers ?? []) for (const row of handler.locations) normalize(row.entry);
}

function combineHistories(left: TickHistory, right: TickHistory) {
  left = locationHistory(left);
  right = locationHistory(right);
  const ticks: number[] = [], times: number[] = [];
  const calls: Record<number, number> = {};
  const traces: Record<number, Trace> = {};
  let a = 0, b = 0, peak = 0;
  while (a < left.times.length || b < right.times.length) {
    const at = a < left.times.length ? left.ticks?.[a] ?? left.firstTick + a : Infinity;
    const bt = b < right.times.length ? right.ticks?.[b] ?? right.firstTick + b : Infinity;
    let time = 0, count = 0;
    const trace = mergeSamples(at <= bt ? left.traces?.[a] : undefined, bt <= at ? right.traces?.[b] : undefined);
    if (trace?.count) traces[ticks.length] = trace;
    if (at <= bt) { time += left.times[a]; count += left.calls?.[a] ?? 1; a++; }
    if (bt <= at) { time += right.times[b]; count += right.calls?.[b] ?? 1; b++; }
    if (count !== 1) calls[ticks.length] = count;
    ticks.push(Math.min(at, bt));
    times.push(time);
    peak = Math.max(peak, time);
  }
  const history = { firstTick: ticks[0] ?? Math.min(left.firstTick, right.firstTick), times, ticks, calls, traces };
  return { history, peak };
}

/** Both periods already use the same server tick denominator. */
export function combineMapPeriods(ticks: EntryGroup[], between: EntryGroup[]): EntryGroup[] {
  if (!between.length) return ticks;
  if (!ticks.length) return between;
  const tickByName = new Map(ticks.map(group => [group.name, group]));
  const betweenByName = new Map(between.map(group => [group.name, group]));
  const names = [...new Set([...tickByName.keys(), ...betweenByName.keys()])];
  return names.map(name => {
    const inTick = tickByName.get(name);
    const betweenTick = betweenByName.get(name);
    if (!inTick) return betweenTick!;
    if (!betweenTick) return inTick;
    const byKey = new Map<string, InstanceEntry>();
    for (const group of [inTick, betweenTick]) for (const entry of group.entries) {
      const key = locationEntryKey(entry, entry.source), existing = byKey.get(key);
      if (!existing) { byKey.set(key, entry); continue; }
      const merged = existing.tickHistory && entry.tickHistory ? combineHistories(existing.tickHistory, entry.tickHistory) : undefined;
      byKey.set(key, { ...existing, rate: existing.rate + entry.rate, traces: mergeSamples(existing.traces, entry.traces),
        peak: merged?.peak ?? Math.max(existing.peak, entry.peak),
        ticks: merged?.history.times.length ?? existing.ticks + entry.ticks, tickHistory: merged?.history });
    }
    const entries = [...byKey.values()].sort((a, b) => b.rate - a.rate).map((entry, index) => ({ ...entry, index }));
    return { name, rate: inTick.rate + betweenTick.rate, entries };
  }).sort((a, b) => b.rate - a.rate);
}

export type ValueMode = 'average' | 'peak' | 'tick';

/** Dimension shares use the same workload and, for Peak, the same tick. */
export function dimensionLoad(groups: EntryGroup[], source: MapSource, mode: ValueMode, selectedTick: number) {
  const values = new Map<string, number>();
  const totalsByTick = new Map<number, number>();
  const byDimension = new Map<string, Map<number, number>>();
  let tick = selectedTick;
  let total = 0;
  for (const { name, entries } of groups) {
    let value = 0, observed = false;
    const byTick = mode === 'peak' ? new Map<number, number>() : undefined;
    for (const entry of entries) {
      if (source !== 'all' && entry.source !== source) continue;
      if (byTick) {
        const history = entry.tickHistory;
        if (!history && entry.peak > 0) return { values, total: 0, tick: undefined };
        if (!history?.times.length) continue;
        observed = true;
        for (let i = 0; i < history.times.length; i++) {
          const tick = history.ticks?.[i] ?? history.firstTick + i;
          const time = history.times[i];
          byTick.set(tick, (byTick.get(tick) ?? 0) + time);
          totalsByTick.set(tick, (totalsByTick.get(tick) ?? 0) + time);
        }
      } else {
        if (mode === 'tick' && !entry.tickHistory?.times.length) continue;
        const time = mode === 'average' ? entry.rate : instanceTiming(entry, selectedTick)?.time ?? 0;
        observed = true;
        value += time;
      }
    }
    if (!observed) continue;
    if (byTick) byDimension.set(name, byTick);
    else {
      values.set(name, value);
      total += value;
    }
  }
  if (mode === 'peak') {
    for (const [candidate, value] of totalsByTick) {
      if (value > total || value === total && candidate < tick) {
        tick = candidate;
        total = value;
      }
    }
    for (const [name, byTick] of byDimension) values.set(name, byTick.get(tick) ?? 0);
  }
  return { values, total, tick: mode === 'average' ? undefined : tick };
}

const tickDate = new Intl.DateTimeFormat('en-GB', {
  year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit',
  second: '2-digit', fractionalSecondDigits: 3, timeZoneName: 'longOffset', hour12: false
});

export function tickStartMillis(starts: Profile['tickStarts'], tick: number): number | undefined {
  if (!starts || !Number.isSafeInteger(tick) || tick < 1) return undefined;
  const offset = starts.offsetsMillis?.[tick - 1];
  if (!Number.isSafeInteger(starts.epochMillis) || !Number.isSafeInteger(offset) || offset < 0) return undefined;
  const millis = starts.epochMillis + offset;
  return Number.isSafeInteger(millis) && Math.abs(millis) <= 8.64e15 ? millis : undefined;
}

export function tickStartLabel(starts: Profile['tickStarts'], tick: number) {
  const millis = tickStartMillis(starts, tick);
  return millis === undefined ? 'Tick start time wasn’t recorded' : tickDate.format(millis);
}

export function readMode(value: string | null, peakMode?: boolean): ValueMode {
  if (value === 'average' || value === 'peak' || value === 'tick') return value;
  return peakMode ? 'peak' : 'average';
}

export function readTick(value: string | null, lastTick: number) {
  const tick = Number(value);
  return Number.isSafeInteger(tick) ? Math.max(1, Math.min(lastTick, tick)) : 1;
}

// Imported reports may contain out-of-order ticks. Index their ordering once
// per immutable history and keep first-match semantics for duplicate ticks.
const orderedTicks = new WeakMap<number[], boolean>();
function timingSlot(history: TickHistory, tick: number) {
  const ticks = history.ticks;
  if (!ticks) return tick - history.firstTick;
  if (ticks.length < 32) return ticks.indexOf(tick);
  let sorted = orderedTicks.get(ticks);
  if (sorted === undefined) {
    sorted = ticks.every((value, i) => Number.isFinite(value) && (!i || ticks[i - 1] <= value));
    orderedTicks.set(ticks, sorted);
  }
  if (!sorted) return ticks.indexOf(tick);
  let lo = 0, hi = ticks.length;
  while (lo < hi) {
    const mid = lo + Math.floor((hi - lo) / 2);
    if (ticks[mid] < tick) lo = mid + 1; else hi = mid;
  }
  return ticks[lo] === tick ? lo : -1;
}

function timingAt(history: TickHistory, slot: number): TickTiming | undefined {
  const time = history.times[slot];
  if (time === undefined) return undefined;
  return {
    tick: history.ticks?.[slot] ?? history.firstTick + slot,
    time,
    calls: history.calls?.[slot] ?? 1,
    traces: history.traces?.[slot]
  };
}

export function instanceTiming(entry: Entry, tick: number): TickTiming | undefined {
  const history = entry.tickHistory;
  return history ? timingAt(history, timingSlot(history, tick)) : undefined;
}

export function peakTick(entry: Entry): TickTiming | undefined {
  const history = entry.tickHistory;
  if (!history) return undefined;
  let peak = 0;
  for (let slot = 1; slot < history.times.length; slot++) {
    if (history.times[slot] > history.times[peak]) peak = slot;
  }
  return timingAt(history, peak);
}

export function entryValue(entry: Entry, mode: ValueMode, tick: number) {
  if (mode === 'peak') return entry.peak;
  if (mode === 'tick') {
    const history = entry.tickHistory;
    return history ? history.times[timingSlot(history, tick)] ?? 0 : 0;
  }
  return entry.rate;
}

function modeParams(mode: ValueMode, tick: number) {
  const params = new URLSearchParams({ mode });
  if (mode === 'tick' || tick > 1) params.set('tick', String(tick));
  return params;
}

export function individualUrl(base: string, mode: ValueMode, tick: number, period?: MapPeriod, work?: string | null) {
  const params = modeParams(mode, tick);
  if (period) params.set('period', period);
  if (work) params.set('work', work);
  return `${base}?${params}`;
}

export function instanceTraceUrl(
  base: string,
  dimension: string,
  entry: InstanceEntry,
  mode: ValueMode,
  tick: number,
  period?: MapPeriod,
  work?: string | null
) {
  const params = modeParams(mode, tick);
  params.set('dimension', dimension);
  params.set('source', entry.source);
  params.set('index', String(entry.index));
  if (period) params.set('period', period);
  if (work) params.set('work', work);
  return `${base}/traces?${params}`;
}

export function instanceCallTicks(trace: CallTrace, entry: Entry) {
  return entry.callTargetId == null ? undefined : trace.objectTicks[entry.callTargetId];
}

export function profileCommand(dimension: string, entry: Entry, mode: 'calls' | 'locations' = 'calls') {
  const entity = entry.entityUuid;
  const { x, y, z } = entry.position;
  const target = entity != null ? `entity ${entity}` : `block ${x} ${y} ${z}`;
  return `/ticksight run 6t ${mode} in ${dimension} ${target}${mode === 'calls' ? ' full' : ''}`;
}

export function instanceCallsUrl(
  base: string,
  entry: InstanceEntry,
  mode: ValueMode,
  tick: number
) {
  const params = new URLSearchParams();
  if (mode === 'peak') params.set('tick', String(peakTick(entry)?.tick ?? 1));
  if (mode === 'tick') params.set('tick', String(tick));
  if (entry.callTargetId != null) params.set('object', String(entry.callTargetId));
  return `${base}/calls${params.size ? `?${params}` : ''}`;
}
