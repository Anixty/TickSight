import { handlerWindow, instanceTiming, locationEntryKey, locationHandlerKey, type MapPeriod, type ValueMode } from './profiling';
import type { Entry, InstanceEntry, LocationHandler, Profile } from './types';

type Window = 'tick' | 'between';
type Observation = { entry: Entry; total: number };
type Primary = Observation & { ambiguous: boolean };
type Place = {
  tick?: Primary;
  between?: Primary;
  phases: { handler: LocationHandler; sample: Observation }[];
};

const windows: Window[] = ['tick', 'between'];
const broad = (window: Window) => window === 'tick' ? 'Server tick' : 'Between ticks';
const phaseNames: Record<string, string> = {
  SERVER_TICK: 'Server tick', SERVER_PRE: 'Server PRE', SERVER_POST: 'Server POST',
  LEVEL_PRE: 'Level PRE', LEVEL_POST: 'Level POST', BETWEEN_TASKS: 'Between-tick tasks'
};
function phaseLabel(phase: string, between?: boolean) {
  const name = phaseNames[phase] ?? phase;
  return between && phase !== 'BETWEEN_TASKS' ? `${name} (between ticks)` : name;
}
const sample = (entry: Entry): Observation => ({ entry, total: entry.rate * entry.ticks });
const duration = (row: Observation | undefined, at?: number) =>
  !row ? undefined : at === undefined ? row.total : instanceTiming(row.entry, at)?.time;

type SourceIndex = { dimensions: Map<string, Map<string, Place>>; handlers: Map<string, LocationHandler> };
const indexes = new WeakMap<Profile, SourceIndex>();

/** Index the measured places once per report. Phase totals are nested parts of primary rows. */
export function indexTickSources(profile: Profile) {
  const locations = profile.locations;
  if (!locations) return undefined;
  const previous = indexes.get(profile);
  if (previous) return previous;
  const dimensions = new Map<string, Map<string, Place>>();
  const handlers = new Map<string, LocationHandler>();
  function place(dim: string, entry: Entry, source: InstanceEntry['source'], create: boolean) {
    let places = dimensions.get(dim);
    if (!places) {
      if (!create) return undefined;
      dimensions.set(dim, places = new Map());
    }
    const key = locationEntryKey(entry, source);
    let value = places.get(key);
    if (!value && create) places.set(key, value = { phases: [] });
    return value;
  }
  for (const window of windows) {
    for (const source of ['entities', 'blocks'] as const) {
      const groups = window === 'tick' ? profile[source]
        : source === 'blocks' ? locations.betweenBlocks : locations.betweenEntities;
      for (const [dim, entries] of Object.entries(groups ?? {})) for (const entry of entries) {
        const value = place(dim, entry, source, true)!;
        if (value[window]) value[window]!.ambiguous = true;
        else value[window] = { ...sample(entry), ambiguous: false };
      }
    }
  }
  for (const handler of locations.phases?.handlers ?? []) {
    handlers.set(locationHandlerKey(handler), handler);
    for (const { dimension, entry } of handler.locations) {
      place(dimension, entry, entry.entityId == null ? 'blocks' : 'entities', false)?.phases.push({ handler, sample: sample(entry) });
    }
  }
  const index = { dimensions, handlers };
  indexes.set(profile, index);
  return index;
}

function labelsAt(place: Place, period: MapPeriod, labels: Set<string>, at?: number) {
  const times = { tick: duration(place.tick, at), between: duration(place.between, at) };
  const residuals: { window: Window; time: number }[] = [];
  for (const window of windows) {
    if (period !== 'all' && period !== window) continue;
    const time = times[window];
    if (time == null) continue;
    const other = window === 'tick' ? 'between' : 'tick';
    const phases = new Set<string>();
    let covered = 0;
    if (!place[window]?.ambiguous) for (const { handler, sample } of place.phases) {
      const observed = handlerWindow(handler);
      // A legacy handler can combine both windows. Assign it only if this place
      // could have contributed in exactly one window for the selected interval.
      if (observed == null ? place[other] && (times[other] != null || !place[other]?.entry.tickHistory)
        : observed !== (window === 'between')) continue;
      const ns = duration(sample, at);
      if (ns == null || ns <= 0) continue;
      covered += ns;
      phases.add(phaseLabel(handler.phase, window === 'between'));
    }
    // Raw rates are floating averages of integer nanoseconds.
    const tolerance = Math.max(0.5, Math.abs(time) * Number.EPSILON * 8);
    if (covered <= time + tolerance) for (const phase of phases) labels.add(phase);
    if (!phases.size || Math.abs(covered - time) > tolerance)
      residuals.push({ window, time: covered > time + tolerance ? time : Math.max(0, time - covered) });
  }
  // Older files can retain a phase for this exact place without recording
  // which of the two windows it occupied. The union still proves that phase.
  if (period === 'all' && times.tick != null && times.between != null && !place.tick?.ambiguous && !place.between?.ambiguous) {
    const remainder = residuals.reduce((n, row) => n + row.time, 0);
    const unassigned = new Set<string>();
    let measured = 0;
    for (const { handler, sample } of place.phases) if (handlerWindow(handler) == null) {
      const ns = duration(sample, at);
      if (ns != null && ns > 0) { unassigned.add(phaseLabel(handler.phase)); measured += ns; }
    }
    const tolerance = Math.max(0.5, remainder * Number.EPSILON * 8);
    if (measured > 0 && measured <= remainder + tolerance) {
      for (const phase of unassigned) labels.add(phase);
      if (Math.abs(measured - remainder) <= tolerance) return;
    }
  }
  for (const { window } of residuals) labels.add(broad(window));
}

export function tickSource(index: ReturnType<typeof indexTickSources>, dim: string, entry: InstanceEntry,
                          period: MapPeriod, mode: ValueMode, tick: number, projected: boolean) {
  if (!index || (mode === 'tick' && !instanceTiming(entry, tick))) return '—';
  if (projected) {
    const handler = entry.locationWorkKey ? index.handlers.get(entry.locationWorkKey) : undefined;
    return handler ? phaseLabel(handler.phase, handlerWindow(handler)) : '—';
  }
  const place = index.dimensions.get(dim)?.get(locationEntryKey(entry, entry.source));
  if (!place) return '—';
  if (period !== 'all' && place[period]?.ambiguous) return broad(period);
  const labels = new Set<string>();
  if (mode === 'peak') {
    const h = entry.tickHistory;
    if (h) for (let i = 0; i < h.times.length; i++) {
      if (h.times[i] === entry.peak) labelsAt(place, period, labels, h.ticks?.[i] ?? h.firstTick + i);
    }
    if (!labels.size) {
      const candidates = windows.filter(w => (period === 'all' || period === w) && place[w]);
      if (candidates.length === 1) labels.add(broad(candidates[0]));
    }
  } else labelsAt(place, period, labels, mode === 'tick' ? tick : undefined);
  return [...labels].join(' · ') || '—';
}
