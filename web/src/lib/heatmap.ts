import type { Entry, InstanceEntry } from './types';
import { mapAttributionLabel, entryValue, instanceTiming, profileCommand, type MapPeriod, type ValueMode } from './profiling';

export type MapSource = 'all' | 'blocks' | 'entities';

const resourceId = /^[a-z0-9_.-]+:[a-z0-9_./-]+$/;
function registryIds(entry: Entry) {
  const detail = entry.locationDetail;
  return [entry.type, detail?.block, detail?.blockEntity, detail?.entity, detail?.api,
    entry.locationAttribution === 'host' ? detail?.item : undefined,
    entry.locationKind === 'registry_port_host' ? detail?.portKey : undefined]
    .filter((id): id is string => !!id && resourceId.test(id));
}

export function matchesRegistryId(entry: Entry, filter: string) {
  if (!filter) return true;
  const namespace = filter.endsWith(':*') ? filter.slice(0, -1) : filter.endsWith(':') ? filter
    : filter.includes(':') ? undefined : filter + ':';
  return registryIds(entry).some(id => namespace ? id.startsWith(namespace) : id === filter);
}

export function mapRegistryIds(groups: readonly { entries: Entry[] }[]) {
  const ids = new Set<string>();
  for (const { entries } of groups) for (const entry of entries) for (const id of registryIds(entry)) {
    ids.add(id);
    ids.add(id.slice(0, id.indexOf(':') + 1));
  }
  return [...ids].sort();
}
export interface MapRect { minX: number; minZ: number; maxX: number; maxZ: number }
export const mapSizes = [1, 16, 512] as const;
export const mapNames = ['Block', 'Chunk', 'Region'];
export const minimumMerge = 2;
export const maximumMerge = 80;
export const defaultMerge = 16;
export function mergeThreshold(value: unknown) {
  const parsed = Number(value);
  return Number.isFinite(parsed) ? Math.max(minimumMerge, Math.min(maximumMerge, parsed)) : defaultMerge;
}
export const cellKey = (x: number, z: number) => `${x},${z}`;
export const cellOrigin = (value: number, size: number) => Math.floor(value / size) * size;
export function chunkTeleport(chunkX: number, chunkZ: number) {
  return { x: chunkX * 16 + 8, y: '~' as const, z: chunkZ * 16 + 8 };
}
export const mapCell = (x: number, z: number, size: number): MapRect => ({
  minX: cellOrigin(x, size), minZ: cellOrigin(z, size),
  maxX: cellOrigin(x, size) + size, maxZ: cellOrigin(z, size) + size
});
export function mapSelectionRect(fromX: number, fromZ: number, toX: number, toZ: number, size: number): MapRect {
  const from = mapCell(fromX, fromZ, size), to = mapCell(toX, toZ, size);
  return { minX: Math.min(from.minX, to.minX), minZ: Math.min(from.minZ, to.minZ),
    maxX: Math.max(from.maxX, to.maxX), maxZ: Math.max(from.maxZ, to.maxZ) };
}
export const inRects = (x: number, z: number, rects: MapRect[]) =>
  rects.some(r => x >= r.minX && x < r.maxX && z >= r.minZ && z < r.maxZ);

export function cellSize(pixelsPerBlock: number, mergePixels: number): (typeof mapSizes)[number] {
  return mapSizes.find(size => size * pixelsPerBlock >= mergeThreshold(mergePixels)) ?? mapSizes[mapSizes.length - 1];
}

/** Subtract one rectangle with at most four output rectangles; no block enumeration. */
function cutRect(rect: MapRect, cut: MapRect): MapRect[] {
  const x1 = Math.max(rect.minX, cut.minX), z1 = Math.max(rect.minZ, cut.minZ);
  const x2 = Math.min(rect.maxX, cut.maxX), z2 = Math.min(rect.maxZ, cut.maxZ);
  if (x1 >= x2 || z1 >= z2) return [rect];
  return [
    { minX: rect.minX, minZ: rect.minZ, maxX: rect.maxX, maxZ: z1 },
    { minX: rect.minX, minZ: z2, maxX: rect.maxX, maxZ: rect.maxZ },
    { minX: rect.minX, minZ: z1, maxX: x1, maxZ: z2 },
    { minX: x2, minZ: z1, maxX: rect.maxX, maxZ: z2 }
  ].filter(r => r.minX < r.maxX && r.minZ < r.maxZ);
}

export function isRectSelected(existing: MapRect[], rect: MapRect) {
  let remaining = [rect];
  for (const part of existing) {
    remaining = remaining.flatMap(candidate => cutRect(candidate, part));
    if (!remaining.length) return true;
  }
  return false;
}

function mergeAdjacent(rects: MapRect[]) {
  let result = rects;
  let before: number;
  do {
    before = result.length;
    for (const horizontal of [true, false]) {
      const groups = new Map<string, MapRect[]>();
      for (const rect of result) {
        const key = horizontal ? `${rect.minZ},${rect.maxZ}` : `${rect.minX},${rect.maxX}`;
        const group = groups.get(key);
        if (group) group.push(rect); else groups.set(key, [rect]);
      }
      result = [];
      for (const group of groups.values()) {
        group.sort((a, b) => horizontal ? a.minX - b.minX : a.minZ - b.minZ);
        for (const rect of group) {
          const last = result[result.length - 1];
          if (last && (horizontal
            ? last.minZ === rect.minZ && last.maxZ === rect.maxZ && last.maxX === rect.minX
            : last.minX === rect.minX && last.maxX === rect.maxX && last.maxZ === rect.minZ)) {
            if (horizontal) last.maxX = rect.maxX; else last.maxZ = rect.maxZ;
          } else result.push({ ...rect });
        }
      }
    }
  } while (result.length < before);
  return result;
}

/** A single area represented by disjoint rectangles. The gesture's mode is fixed at its start. */
export function selectRect(existing: MapRect[], rect: MapRect, subtract: boolean) {
  if (subtract) return mergeAdjacent(existing.flatMap(part => cutRect(part, rect)));
  let added = [rect];
  for (const part of existing) added = added.flatMap(candidate => cutRect(candidate, part));
  return mergeAdjacent([...existing, ...added]);
}

/** Follow shared sides, excluding corner-only contact; work on rectangles, not blocks. */
export function selectionComponent(rects: MapRect[], x: number, z: number): MapRect[] {
  const start = rects.findIndex(rect => inRects(x, z, [rect]));
  if (start < 0) return [];
  const sides = [new Map<number, number[]>(), new Map<number, number[]>(),
    new Map<number, number[]>(), new Map<number, number[]>()];
  rects.forEach((rect, index) => {
    [rect.minX, rect.maxX, rect.minZ, rect.maxZ].forEach((at, side) => {
      const group = sides[side].get(at);
      if (group) group.push(index); else sides[side].set(at, [index]);
    });
  });
  const found = new Set([start]), queue = [start];
  for (let next = 0; next < queue.length; next++) {
    const rect = rects[queue[next]];
    [rect.minX, rect.maxX, rect.minZ, rect.maxZ].forEach((at, side) => {
      for (const index of sides[side ^ 1].get(at) ?? []) {
        const other = rects[index];
        const overlaps = side < 2 ? Math.max(rect.minZ, other.minZ) < Math.min(rect.maxZ, other.maxZ)
          : Math.max(rect.minX, other.minX) < Math.min(rect.maxX, other.maxX);
        if (overlaps && !found.has(index)) { found.add(index); queue.push(index); }
      }
    });
  }
  return mergeAdjacent(queue.map(index => rects[index]));
}

export function mapTrackTarget(selection: MapRect[], x: number, z: number, size: number) {
  const component = selectionComponent(selection, x, z);
  return { rects: component.length ? component : [mapCell(x, z, size)], selected: component.length > 0 };
}

export function mapBlockCommand(dimension: string, x: number, y: number, z: number, locations = false) {
  return `/ticksight run 5 ${locations ? 'locations' : 'sample'} in ${dimension} block ${Math.floor(x)} ${y} ${Math.floor(z)}`;
}

export function mapAreaCommand(dimension: string, rects: MapRect[], locations = false) {
  const prefix = `/ticksight run 5 ${locations ? 'locations' : 'sample'} in ${dimension}`;
  const rect = rects[0];
  if (rects.length === 1 && [rect.minX, rect.minZ, rect.maxX, rect.maxZ].every(value => value % 16 === 0)) {
    const first = `${rect.minX / 16} ${rect.minZ / 16}`;
    const last = `${rect.maxX / 16 - 1} ${rect.maxZ / 16 - 1}`;
    return `${prefix} chunks ${first}${first === last ? '' : ` to ${last}`}`;
  }
  return `${prefix} xz "${rects.map(rect => `${rect.minX},${rect.minZ},${rect.maxX},${rect.maxZ}`).join(';')}"`;
}

export function mapTrackCommands(dimension: string, index: ReturnType<typeof spatialIndex>, target: ReturnType<typeof mapTrackTarget>,
  mode: ValueMode = 'average', tick = 1, locations = false) {
  if (!/^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(dimension)) return [];
  const rect = target.rects[0];
  if (!target.selected && rect.maxX - rect.minX === 1 && rect.maxZ - rect.minZ === 1) {
    const all = index.rowsIn(target.rects, 'average', tick);
    const at = mode === 'peak' ? index.metric(all, 'peak', tick).tick : tick;
    const valueMode = mode === 'peak' ? 'tick' : mode;
    const column = valueMode === 'average' ? all : all.filter(entry => instanceTiming(entry, at) !== undefined);
    const values = column.map(entry => Math.max(0, entryValue(entry, valueMode, at)));
    const total = values.reduce((sum, value) => sum + value, 0);
    if (column.length) return column.map((entry, i) => {
      const identity = entry.entityUuid ? ` · ${entry.entityUuid}` : '';
      const role = mapAttributionLabel(entry);
      const label = `${role ? `${role} · ` : ''}${entry.type}${identity} · Y ${entry.position.y} · ${total > 0 ? (100 * values[i] / total).toFixed(1) : '0'}%`;
      return { label, command: profileCommand(dimension, entry, locations ? 'locations' : 'calls') };
    });
    return [{ label: 'Copy column command', command: mapAreaCommand(dimension, target.rects, locations) }];
  }
  return [{ label: 'Copy profiling command', command: mapAreaCommand(dimension, target.rects, locations) }];
}
export const chatCommandLimit = 256;
export const commandForClipboard = (command: string) => command.length > chatCommandLimit ? command.slice(1) : command;

export interface MapEdge { x1: number; z1: number; x2: number; z2: number }
export function selectionEdges(rects: MapRect[]): MapEdge[] {
  const lines = new Map<string, { horizontal: boolean; at: number; events: Map<number, number> }>();
  function edge(horizontal: boolean, at: number, start: number, end: number, sign: number) {
    const key = `${horizontal}/${at}`;
    let line = lines.get(key);
    if (!line) { line = { horizontal, at, events: new Map() }; lines.set(key, line); }
    line.events.set(start, (line.events.get(start) ?? 0) + sign);
    line.events.set(end, (line.events.get(end) ?? 0) - sign);
  }
  for (const r of rects) {
    edge(true, r.minZ, r.minX, r.maxX, 1); edge(true, r.maxZ, r.minX, r.maxX, -1);
    edge(false, r.minX, r.minZ, r.maxZ, 1); edge(false, r.maxX, r.minZ, r.maxZ, -1);
  }
  const result: MapEdge[] = [];
  for (const line of lines.values()) {
    let previous: number | undefined, count = 0;
    for (const [position, change] of [...line.events].sort((a, b) => a[0] - b[0])) {
      if (previous !== undefined && count !== 0 && position > previous) result.push(line.horizontal
        ? { x1: previous, z1: line.at, x2: position, z2: line.at }
        : { x1: line.at, z1: previous, x2: line.at, z2: position });
      count += change; previous = position;
    }
  }
  return result;
}

export function scaleBar(pixelsPerBlock: number, availableWidth: number) {
  const target = Math.max(1, Math.min(140, availableWidth * .28)) / pixelsPerBlock;
  const power = 10 ** Math.floor(Math.log10(Math.max(Number.MIN_VALUE, target)));
  const leading = target / power;
  const blocks = (leading >= 5 ? 5 : leading >= 2 ? 2 : 1) * power;
  return { blocks, pixels: blocks * pixelsPerBlock };
}

export function unionArea(rects: MapRect[]) {
  const xs = [...new Set(rects.flatMap(r => [r.minX, r.maxX]))].sort((a, b) => a - b);
  let area = 0;
  for (let i = 1; i < xs.length; i++) {
    const strips = rects.filter(r => r.minX < xs[i] && r.maxX > xs[i - 1])
      .map(r => [r.minZ, r.maxZ]).sort((a, b) => a[0] - b[0]);
    let start: number | undefined, end = 0, length = 0;
    for (const [a, b] of strips) {
      if (start === undefined) { start = a; end = b; }
      else if (a > end) { length += end - start; start = a; end = b; }
      else end = Math.max(end, b);
    }
    area += (length + (start === undefined ? 0 : end - start)) * (xs[i] - xs[i - 1]);
  }
  return area;
}

const matchesSource = (entry: InstanceEntry, source: MapSource) => source === 'all' || entry.source === source;
const timingExists = (entry: InstanceEntry, tick: number) => instanceTiming(entry, tick) !== undefined;

function smallChunkRange(rects: MapRect[], limit: number) {
  if (rects.length !== 1) return;
  const rect = rects[0];
  const minX = cellOrigin(rect.minX, 16), minZ = cellOrigin(rect.minZ, 16);
  const columns = Math.ceil((rect.maxX - minX) / 16), rows = Math.ceil((rect.maxZ - minZ) / 16);
  if (columns * rows <= Math.min(1024, limit)) return { minX, minZ, columns, rows };
}

export function entryInMapRects(entry: InstanceEntry, rects: MapRect[]) {
  return entry.locationKind === 'chunk' ? isRectSelected(rects, mapCell(entry.position.x, entry.position.z, 16))
    : inRects(entry.position.x, entry.position.z, rects);
}

export function mapRowQuery(entries: InstanceEntry[], source: MapSource) {
  const selected = source === 'all' ? entries : entries.filter(entry => matchesSource(entry, source));
  let byChunk: Map<string, number[]> | undefined;
  return function rowsIn(rects: MapRect[], mode: ValueMode, tick: number) {
    const matches = (entry: InstanceEntry) => entryInMapRects(entry, rects)
      && (mode === 'average' || timingExists(entry, tick));
    const range = smallChunkRange(rects, selected.length);
    if (!range || selected.length < 64) return selected.filter(matches);
    if (!byChunk) {
      byChunk = new Map();
      for (let i = 0; i < selected.length; i++) {
        const pos = selected[i].position;
        const key = cellKey(cellOrigin(pos.x, 16), cellOrigin(pos.z, 16));
        const rows = byChunk.get(key);
        if (rows) rows.push(i); else byChunk.set(key, [i]);
      }
    }
    const candidates: number[] = [];
    for (let x = 0; x < range.columns; x++) for (let z = 0; z < range.rows; z++) {
      const rows = byChunk.get(cellKey(range.minX + x * 16, range.minZ + z * 16));
      if (rows) for (const row of rows) candidates.push(row);
    }
    // Preserve report order for ties and floating-point summation across chunks.
    if (range.columns * range.rows > 1) candidates.sort((a, b) => a - b);
    return candidates.map(i => selected[i]).filter(matches);
  };
}

export interface MapMetric { value: number; tick: number; denominator: number; percent: number }
export interface MapSummary extends MapMetric {
  objects: number; blocks: number; entities: number; columns: number;
  coveredChunks: number; totalChunks: number; coverage: number;
  minY?: number; maxY?: number;
  recordedTicks?: number; recordedCalls: number;
  callerValue: number;
  hostValue: number;
  hottest: { entry: InstanceEntry; value: number }[];
}
export interface MapBucket { rect: MapRect; entries: InstanceEntry[]; metric: MapMetric; coverage: number; order: number }

export function mapColorScale(cells: Iterable<MapBucket>, parentSize?: number) {
  const parentKey = parentSize === undefined ? undefined : (cell: MapBucket) =>
    cellKey(cellOrigin(cell.rect.minX, parentSize), cellOrigin(cell.rect.minZ, parentSize));
  const localPeaks = new Map<string, number>();
  let maximum = 0;
  for (const cell of cells) {
    const value = cell.metric.value;
    maximum = Math.max(maximum, value);
    if (parentKey) {
      const key = parentKey(cell);
      localPeaks.set(key, Math.max(localPeaks.get(key) ?? 0, value));
    }
  }
  return {
    maximum,
    fraction(cell: MapBucket) {
      const peak = parentKey ? localPeaks.get(parentKey(cell)) ?? 0 : maximum;
      return peak > 0 ? cell.metric.value / peak : 0;
    }
  };
}

/** On a dense map, look up only cells near the canvas and preserve painter order. */
export function viewportBuckets(cells: Map<string, MapBucket>, size: number, view: MapRect): Iterable<MapBucket> {
  const x0 = Math.floor(view.minX / size) - 1, z0 = Math.floor(view.minZ / size) - 1;
  const nx = Math.ceil(view.maxX / size) - x0 + 1, nz = Math.ceil(view.maxZ / size) - z0 + 1;
  if (nx * nz * 4 >= cells.size) return cells.values();
  const visible: MapBucket[] = [];
  for (let x = 0; x < nx; x++) for (let z = 0; z < nz; z++) {
    const cell = cells.get(cellKey((x0 + x) * size, (z0 + z) * size));
    if (cell) visible.push(cell);
  }
  return visible.sort((a, b) => a.order - b.order);
}

/** Sparse object/tick index; never allocates a full world grid. */
export function spatialIndex(entries: InstanceEntry[], source: MapSource, ticks: number, lastTick: number) {
  const selected = source === 'all' ? entries : entries.filter(entry => matchesSource(entry, source));
  const history = entries.length > 0 && lastTick > 0 && entries.every(entry => !!entry.tickHistory);
  const allChunks = new Map<string, MapRect>();
  for (const entry of entries) {
    if (!(entry.ticks > 0)) continue;
    const rect = mapCell(entry.position.x, entry.position.z, 16);
    allChunks.set(cellKey(rect.minX, rect.minZ), rect);
  }
  function indexTimeline() {
    const totals = new Map<number, number>(), chunks = new Map<number, Set<string>>();
    for (const entry of entries) {
      const h = entry.tickHistory;
      if (!h) continue;
      const key = cellKey(cellOrigin(entry.position.x, 16), cellOrigin(entry.position.z, 16));
      const include = matchesSource(entry, source);
      for (let i = 0; i < h.times.length; i++) {
        const tick = h.ticks?.[i] ?? h.firstTick + i;
        let keys = chunks.get(tick);
        if (!keys) { keys = new Set(); chunks.set(tick, keys); }
        keys.add(key);
        if (include) totals.set(tick, (totals.get(tick) ?? 0) + h.times[i]);
      }
    }
    return { totals, chunks };
  }
  let timeline: ReturnType<typeof indexTimeline>;
  const timelineIndex = () => timeline ??= indexTimeline();
  const averageTotal = selected.reduce((sum, entry) => sum + entry.rate, 0);
  function tickedChunks(tick: number) {
    if (!tick) return [...allChunks.values()];
    const chunks: MapRect[] = [];
    for (const key of timelineIndex().chunks.get(tick) ?? []) {
      const chunk = allChunks.get(key);
      if (chunk) chunks.push(chunk);
    }
    return chunks;
  }
  // Group occupied chunks once per coarse resolution. Moving between ticks
  // only tests membership, even when adjacent cells peak at different ticks.
  let regionSize = 0, regionChunks = new Map<string, string[]>();
  function cellCoverage(rect: MapRect, size: number, tick: number) {
    const unit = Math.max(16, size);
    const key = cellKey(cellOrigin(rect.minX, unit), cellOrigin(rect.minZ, unit));
    const atTick = tick ? timelineIndex().chunks.get(tick) : undefined;
    if (tick && !atTick) return 0;
    if (unit === 16) return Number(allChunks.has(key) && (!atTick || atTick.has(key)));
    if (regionSize !== size) {
      regionSize = size;
      regionChunks = new Map();
      for (const [chunkKey, chunk] of allChunks) {
        const regionKey = cellKey(cellOrigin(chunk.minX, size), cellOrigin(chunk.minZ, size));
        const keys = regionChunks.get(regionKey);
        if (keys) keys.push(chunkKey); else regionChunks.set(regionKey, [chunkKey]);
      }
    }
    const keys = regionChunks.get(key) ?? [];
    const count = atTick ? keys.reduce((n, key) => n + Number(atTick.has(key)), 0) : keys.length;
    return count / (size * size / 256);
  }
  function metric(rows: InstanceEntry[], mode: ValueMode, tick: number): MapMetric {
    let value = 0;
    let actualTick = tick;
    if (mode === 'average') value = rows.reduce((sum, entry) => sum + entry.rate, 0);
    else if (mode === 'tick') value = rows.reduce((sum, entry) => sum + (instanceTiming(entry, tick)?.time ?? 0), 0);
    else {
      const sums = new Map<number, number>();
      for (const entry of rows) {
        const h = entry.tickHistory;
        if (!h) continue;
        for (let i = 0; i < h.times.length; i++) {
          const t = h.ticks?.[i] ?? h.firstTick + i;
          sums.set(t, (sums.get(t) ?? 0) + h.times[i]);
        }
      }
      let found = false;
      for (const [t, sum] of sums) if (!found || sum > value || sum === value && t < actualTick) {
        found = true; value = sum; actualTick = t;
      }
    }
    const denominator = mode === 'average' ? averageTotal : timelineIndex().totals.get(actualTick) ?? 0;
    return { value, tick: actualTick, denominator, percent: denominator > 0 ? 100 * value / denominator : 0 };
  }
  const rowsIn = mapRowQuery(selected, 'all');
  function summarize(rects: MapRect[], mode: ValueMode, tick: number): MapSummary {
    const allRows = rowsIn(rects, 'average', tick);
    const m = metric(allRows, mode, tick);
    const rows = mode === 'average' ? allRows : allRows.filter(entry => timingExists(entry, m.tick));
    const chunkRects = rects.map(r => ({ minX: Math.floor(r.minX / 16), minZ: Math.floor(r.minZ / 16),
      maxX: Math.ceil(r.maxX / 16), maxZ: Math.ceil(r.maxZ / 16) }));
    const totalChunks = unionArea(chunkRects);
    const coverageTick = mode === 'average' ? 0 : m.tick;
    const range = smallChunkRange(rects, allChunks.size);
    let coveredChunks = 0;
    if (range) {
      const atTick = coverageTick ? timelineIndex().chunks.get(coverageTick) : undefined;
      for (let x = 0; x < range.columns; x++) for (let z = 0; z < range.rows; z++) {
        const key = cellKey(range.minX + x * 16, range.minZ + z * 16);
        if (allChunks.has(key) && (!coverageTick || atTick?.has(key))) coveredChunks++;
      }
    } else {
      for (const chunk of tickedChunks(coverageTick)) {
        if (rects.some(r => r.minX < chunk.maxX && r.maxX > chunk.minX && r.minZ < chunk.maxZ && r.maxZ > chunk.minZ)) coveredChunks++;
      }
    }
    let minY: number | undefined, maxY: number | undefined;
    const columns = new Set<string>();
    const recordedTicks = new Set<number>();
    const hottest: MapSummary['hottest'] = [];
    let firstCaller: MapSummary['hottest'][number] | undefined;
    let firstHost: MapSummary['hottest'][number] | undefined;
    let hostValue = 0;
    let callerValue = 0;
    let recordedCalls = 0;
    let blocks = 0;
    for (const entry of rows) {
      const { x, y, z } = entry.position;
      columns.add(cellKey(x, z));
      if (entry.locationKind !== 'chunk') {
        minY = Math.min(minY ?? y, y); maxY = Math.max(maxY ?? y, y);
      }
      if (entry.source === 'blocks') blocks++;
      const timing = mode === 'average' ? undefined : instanceTiming(entry, m.tick);
      if (mode === 'average' && entry.tickHistory) {
        const h = entry.tickHistory;
        for (let i = 0; i < h.times.length; i++) {
          recordedTicks.add(h.ticks?.[i] ?? h.firstTick + i);
          recordedCalls += h.calls?.[i] ?? 1;
        }
      } else if (mode === 'average') recordedCalls += entry.ticks;
      else if (timing) { recordedCalls += timing.calls; recordedTicks.add(m.tick); }
      const item = { entry, value: mode === 'average' ? entry.rate : timing?.time ?? 0 };
      if (entry.locationAttribution === 'caller') {
        callerValue += item.value;
        if (!firstCaller || item.value > firstCaller.value) firstCaller = item;
      } else if (entry.locationAttribution === 'host') {
        hostValue += item.value;
        if (!firstHost || item.value > firstHost.value) firstHost = item;
      }
      hottest.push(item);
      hottest.sort((a, b) => b.value - a.value);
      if (hottest.length > 3) hottest.pop();
    }
    if (firstCaller && !hottest.includes(firstCaller)) hottest.push(firstCaller);
    if (firstHost && !hottest.includes(firstHost)) hottest.push(firstHost);
    return { ...m, callerValue, hostValue, objects: rows.length, blocks, entities: rows.length - blocks, columns: columns.size,
      coveredChunks, totalChunks, coverage: totalChunks ? coveredChunks / totalChunks : 0, minY, maxY,
      recordedTicks: history ? recordedTicks.size : undefined, recordedCalls, hottest };
  }
  function buckets(size: number, mode: ValueMode, tick: number) {
    const cells = new Map<string, MapBucket>();
    for (const entry of selected) {
      if (entry.locationKind === 'chunk' && size < 16) continue;
      if (mode === 'tick' && !timingExists(entry, tick)) continue;
      const rect = mapCell(entry.position.x, entry.position.z, size);
      const key = cellKey(rect.minX, rect.minZ);
      let cell = cells.get(key);
      if (!cell) {
        cell = { rect, entries: [], metric: { value: 0, denominator: 0, percent: 0, tick }, coverage: 0, order: cells.size };
        cells.set(key, cell);
      }
      cell.entries.push(entry);
    }
    for (const cell of cells.values()) {
      cell.metric = metric(cell.entries, mode, tick);
      cell.coverage = cellCoverage(cell.rect, size, mode === 'average' ? 0 : cell.metric.tick);
    }
    return cells;
  }
  return { entries, selected, history, ticks, lastTick, averageTotal, metric, buckets, summarize, tickedChunks, cellCoverage, rowsIn };
}

export function parseMapRects(params: URLSearchParams): MapRect[] {
  return params.getAll('xz').flatMap(value => {
    const a = value.split(',').map(Number);
    return a.length === 4 && a.every(v => Number.isSafeInteger(v) && Math.abs(v) <= 60_000_000)
      && a[0] < a[2] && a[1] < a[3]
      ? [{ minX: a[0], minZ: a[1], maxX: a[2], maxZ: a[3] }] : [];
  });
}

export function mapIndividualUrl(base: string, dimension: string, source: MapSource,
  rects: MapRect[], mode: ValueMode, tick: number, period?: MapPeriod, work?: string, registryId?: string) {
  const params = new URLSearchParams({ dimension, source, mode, tick: String(tick) });
  if (period) params.set('period', period);
  if (work) params.set('work', work);
  if (registryId) params.set('registry', registryId);
  for (const r of rects) params.append('xz', [r.minX, r.minZ, r.maxX, r.maxZ].join(','));
  return `${base}?${params}`;
}

export function mapTeleport(entries: InstanceEntry[], x: number, z: number) {
  x = Math.floor(x); z = Math.floor(z);
  const heights = new Set(entries.filter(entry => entry.locationKind !== 'chunk' && entry.position.x === x
    && entry.position.z === z).map(entry => entry.position.y));
  return { x, y: heights.size === 1 ? [...heights][0] : '~' as const, z };
}

export function loadColor(fraction: number) {
  // Green → yellow → muted red-orange, rather than a pure red endpoint.
  return `hsl(${120 - 100 * Math.max(0, Math.min(1, fraction))} 62% 46%)`;
}
export interface CoveredChunk { x: number; z: number }
export interface CoveredArea {
  bounds: MapRect;
  distanceToOrigin: number;
}

type Span = { min: number; max: number };
type AreaBucket = CoveredArea & {
  x: number; z: number; parent: number; size: number;
  rows: Map<number, Span>; columns: Map<number, Span>;
};

// 16 regions = 512 chunks. Measure the gap between the covered chunk edges.
const areaGap = 16 * 32;
const areaBucketSize = areaGap / 2;
const gapSquared = (x: number, z: number) => x * x + z * z;
const axisGap = (a: number, b: number) => Math.max(0, Math.abs(a - b) - 1);

function addToSpan(spans: Map<number, Span>, key: number, value: number) {
  const span = spans.get(key);
  if (span) { span.min = Math.min(span.min, value); span.max = Math.max(span.max, value); }
  else spans.set(key, { min: value, max: value });
}

function extendArea(area: CoveredArea, bounds: MapRect, distance: number) {
  area.bounds.minX = Math.min(area.bounds.minX, bounds.minX);
  area.bounds.maxX = Math.max(area.bounds.maxX, bounds.maxX);
  area.bounds.minZ = Math.min(area.bounds.minZ, bounds.minZ);
  area.bounds.maxZ = Math.max(area.bounds.maxZ, bounds.maxZ);
  area.distanceToOrigin = Math.min(area.distanceToOrigin, distance);
}

function areasTouch(a: AreaBucket, b: AreaBucket) {
  const u = a.bounds, v = b.bounds;
  const dx = Math.max(0, v.minX - u.maxX, u.minX - v.maxX);
  const dz = Math.max(0, v.minZ - u.maxZ, u.minZ - v.maxZ);
  if (gapSquared(dx, dz) >= areaGap * areaGap) return false;
  // Facing edges contain every candidate for the closest pair. For each
  // occupied row (or column) we only need its nearest chunk to the other
  // bucket, so even dense coverage has at most 256 candidates per side.
  const [source, target, forward] = a.x !== b.x
    ? [a.rows, b.rows, a.x < b.x] as const : [a.columns, b.columns, a.z < b.z] as const;
  for (const [i, s] of source) for (const [j, t] of target) {
    if (gapSquared(axisGap(i, j), forward ? t.min - s.max - 1 : s.min - t.max - 1) < areaGap * areaGap)
      return true;
  }
  return false;
}

export function separateCoveredAreas(points: Iterable<CoveredChunk>): CoveredArea[] {
  const buckets = new Map<string, number>();
  const occupied: AreaBucket[] = [];
  for (const { x, z } of points) {
    if (!Number.isSafeInteger(x) || !Number.isSafeInteger(z)) continue;
    const bx = Math.floor(x / areaBucketSize), bz = Math.floor(z / areaBucketSize);
    const key = cellKey(bx, bz);
    const bounds = { minX: x, maxX: x + 1, minZ: z, maxZ: z + 1 };
    const distance = gapSquared(Math.max(x, -x - 1, 0), Math.max(z, -z - 1, 0));
    const id = buckets.get(key);
    let bucket: AreaBucket;
    if (id === undefined) {
      const parent = occupied.length;
      buckets.set(key, parent);
      bucket = { x: bx, z: bz, parent, size: 1, bounds, distanceToOrigin: distance,
        rows: new Map(), columns: new Map() };
      occupied.push(bucket);
    } else {
      bucket = occupied[id];
      extendArea(bucket, bounds, distance);
    }
    addToSpan(bucket.rows, z, x);
    addToSpan(bucket.columns, x, z);
  }

  function root(index: number): number {
    const bucket = occupied[index];
    if (bucket.parent !== index) bucket.parent = root(bucket.parent);
    return bucket.parent;
  }

  // A bucket's diagonal is shorter than the gap. Only occupied buckets
  // within two bucket widths can connect, regardless of map extent.
  for (const [i, bucket] of occupied.entries()) {
    for (let x = bucket.x - 2; x <= bucket.x + 2; x++) for (let z = bucket.z - 2; z <= bucket.z + 2; z++) {
      const j = buckets.get(cellKey(x, z));
      if (j === undefined || j <= i) continue;
      let a = root(i), b = root(j);
      if (a === b || !areasTouch(bucket, occupied[j])) continue;
      if (occupied[a].size < occupied[b].size) [a, b] = [b, a];
      occupied[b].parent = a;
      occupied[a].size += occupied[b].size;
    }
  }

  const groups = new Map<number, CoveredArea>();
  for (const [i, bucket] of occupied.entries()) {
    const id = root(i), group = groups.get(id);
    if (group) extendArea(group, bucket.bounds, bucket.distanceToOrigin);
    else groups.set(id, { bounds: { ...bucket.bounds }, distanceToOrigin: bucket.distanceToOrigin });
  }
  return [...groups.values()].map(area => ({
    bounds: { minX: area.bounds.minX * 16, maxX: area.bounds.maxX * 16,
      minZ: area.bounds.minZ * 16, maxZ: area.bounds.maxZ * 16 },
    distanceToOrigin: area.distanceToOrigin
  })).sort((a, b) => a.distanceToOrigin - b.distanceToOrigin ||
    a.bounds.minX - b.bounds.minX || a.bounds.minZ - b.bounds.minZ);
}
