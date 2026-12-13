import { tick } from 'svelte';

const SHOW_DELAY = 200;
const EDGE_DELAY = 300;
const FINISH_DELAY = 120;
const pending = new Set<{ fraction: number | null; edge: number; edgeSince: number }>();
let starting = true;
let navigating = false;
let startedAt: number | undefined;
let renderedEdgeSince: number | undefined;
let timer: ReturnType<typeof setTimeout>;

export type ReportProgress = (fraction: number | null) => void;

function renderProgress() {
  clearTimeout(timer);
  const bar = document.getElementById('data-progress');
  if (!bar) return;
  const now = performance.now();
  if (!starting && !navigating && !pending.size) {
    const wasVisible = startedAt !== undefined && now - startedAt >= SHOW_DELAY;
    startedAt = undefined;
    delete bar.dataset.delay;
    if (!wasVisible) {
      bar.hidden = true;
      return;
    }
    bar.dataset.mode = 'determinate';
    bar.style.setProperty('--data-fraction', '1');
    bar.removeAttribute('aria-hidden');
    bar.setAttribute('aria-valuenow', '100');
    timer = setTimeout(() => { bar.hidden = true; }, FINISH_DELAY);
    return;
  }

  startedAt ??= starting ? 0 : now;
  const revealIn = SHOW_DELAY - (now - startedAt);
  let refreshIn = Infinity;
  if (revealIn > 0) {
    refreshIn = revealIn;
    bar.setAttribute('aria-hidden', 'true');
    if (bar.dataset.delay === undefined) {
      bar.style.setProperty('--data-reveal-delay', `${revealIn}ms`);
      bar.dataset.delay = '';
    }
  } else {
    delete bar.dataset.delay;
    bar.removeAttribute('aria-hidden');
  }
  const transfer = pending.size === 1 ? pending.values().next().value : undefined;
  const fraction = transfer?.fraction;
  const stallIn = transfer?.edge ? EDGE_DELAY - (now - transfer.edgeSince) : null;
  if (fraction == null || (stallIn !== null && stallIn <= 0)) {
    bar.dataset.mode = 'indeterminate';
    bar.removeAttribute('aria-valuenow');
  } else {
    bar.style.setProperty('--data-fraction', String(fraction));
    bar.setAttribute('aria-valuenow', String(Math.floor(fraction * 100)));
    if (stallIn !== null) {
      if (bar.dataset.mode !== 'edge' || renderedEdgeSince !== transfer?.edgeSince) {
        bar.style.setProperty('--data-stall-delay', `${stallIn}ms`);
        renderedEdgeSince = transfer?.edgeSince;
      }
      bar.dataset.mode = 'edge';
      refreshIn = Math.min(refreshIn, stallIn);
    } else {
      bar.dataset.mode = 'determinate';
    }
  }
  bar.hidden = false;
  if (Number.isFinite(refreshIn)) timer = setTimeout(renderProgress, refreshIn);
}

export function updateNavigationProgress(active: boolean) {
  starting = false;
  navigating = active;
  renderProgress();
}

export async function withDataProgress<T>(work: (report: ReportProgress) => T | Promise<T>): Promise<T> {
  const operation = { fraction: null as number | null, edge: 0, edgeSince: 0 };
  pending.add(operation);
  renderProgress();
  try {
    return await work(fraction => {
      if (fraction === operation.fraction) return;
      const edge = fraction == null ? 0 : fraction <= 0.02 ? -1 : fraction >= 0.98 ? 1 : 0;
      if (edge !== operation.edge) operation.edgeSince = performance.now();
      operation.edge = edge;
      operation.fraction = fraction;
      renderProgress();
    });
  } finally {
    pending.delete(operation);
    renderProgress();
  }
}

export function beforeNextPaint() {
  if (document.hidden) return;
  return new Promise<void>(resolve => {
    // Let the indicator paint before synchronous filtering or sorting blocks the UI.
    let frame = requestAnimationFrame(() => { frame = requestAnimationFrame(finish); });
    const timeout = setTimeout(finish, 100);
    function finish() {
      cancelAnimationFrame(frame);
      clearTimeout(timeout);
      resolve();
    }
  });
}

export async function updateData(update: () => void) {
  await withDataProgress(async () => {
    await beforeNextPaint();
    update();
    await tick();
  });
}
