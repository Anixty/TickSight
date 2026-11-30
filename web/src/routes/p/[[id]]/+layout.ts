import { localData, localReportFile } from '$lib/stores';
import { get } from 'svelte/store';
import type { DataWithDiagnostics, InstanceEntry, Profile, ReportFileDetails } from '../../../lib/types';
import { combineMapPeriods, normalizeLocationHistories } from '../../../lib/profiling';
import { error } from '@sveltejs/kit';

export const ssr = false;

const getEntries = (blocks: Profile['blocks'], entities: Profile['entities'], globalTicks: number) => {
  const result: {
    name: string;
    rate: number;
    entries: InstanceEntry[];
  }[] = [];
  const dimensions = new Set([...Object.keys(blocks), ...Object.keys(entities)]);
  for (const name of dimensions) {
    const combined: InstanceEntry[] = [];
    let rate = 0;
    for (const source of ['entities', 'blocks'] as const) {
      const rows = (source === 'entities' ? entities : blocks)[name] ?? [];
      for (let index = 0; index < rows.length; index++) {
        const entry = rows[index];
        const normalized = globalTicks > 0 ? entry.rate * entry.ticks / globalTicks : 0;
        combined.push({ ...entry, rate: normalized, source, index });
        rate += normalized;
      }
    }
    combined.sort((a, b) => b.rate - a.rate);
    result.push({
      name,
      rate,
      entries: combined
    });
  }
  return result.sort((a, b) => b.rate - a.rate);
};

export async function load({ params, fetch }) {
  let data: DataWithDiagnostics;
  let reportFile: ReportFileDetails | null;
  if (!params.id) {
    const local = get(localData);
    if (!local) error(404, 'No data');
    data = local;
    reportFile = get(localReportFile);
  } else {
    const res = await fetch(`/v1/get/${params.id}`);
    if (!res.ok) error(res.status, res.status === 404 ? 'Profile not found' : 'Could not load the profile');
    const bytes = await res.arrayBuffer();
    data = JSON.parse(new TextDecoder().decode(bytes));
    const encoding = res.headers.get('content-encoding');
    const transferBytes = Number(res.headers.get('content-length'));
    reportFile = {
      bytes: bytes.byteLength,
      source: 'http',
      ...(encoding && encoding !== 'identity' && Number.isSafeInteger(transferBytes) && transferBytes > 0
        ? { transferBytes, encoding } : {})
    };
  }
  const profile = data?.data;
  const diagnostics = data?.diagnostics;
  if (!profile?.entities || !profile.blocks || !Number.isInteger(profile.timelineTicks) || profile.timelineTicks < 0 ||
      typeof diagnostics?.owner?.name !== 'string' || (profile.callTrace && !profile.callTrace.objectTicks)) {
    error(400, 'Expected a TickSight report');
  }
  normalizeLocationHistories(profile);
  const entries = getEntries(profile.blocks, profile.entities, profile.ticks);
  const betweenEntries = profile.locations
    ? getEntries(profile.locations.betweenBlocks, profile.locations.betweenEntities, profile.ticks) : [];
  let allEntries: typeof entries;
  return {
    profile,
    diagnostics,
    reportFile,
    entries,
    betweenEntries,
    getAllEntries: () => allEntries ??= combineMapPeriods(entries, betweenEntries),
    timelineTicks: profile.locations?.betweenTicks.length ? Math.max(profile.timelineTicks, 1) : profile.timelineTicks
  };
}
