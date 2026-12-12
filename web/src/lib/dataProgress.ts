import { tick } from 'svelte';
import { derived, writable } from 'svelte/store';

const pending = writable(0);
export const dataPending = derived(pending, count => count > 0);

export async function withDataProgress<T>(work: () => T | Promise<T>): Promise<T> {
  pending.update(count => count + 1);
  try {
    return await work();
  } finally {
    pending.update(count => count - 1);
  }
}

function beforeNextPaint() {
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
