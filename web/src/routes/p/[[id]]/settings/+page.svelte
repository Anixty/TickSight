<script lang="ts">
  import { readTooltipWidth, writeTooltipWidth, minimumTooltipWidth, readLegacyHeatmapScale, writeLegacyHeatmapScale } from '$lib/mapLayers';

  let width = readTooltipWidth();
  let legacyScale = readLegacyHeatmapScale();

  function changeWidth(event: Event & { currentTarget: HTMLInputElement }) {
    const input = event.currentTarget;
    width = writeTooltipWidth(input.valueAsNumber);
    input.value = String(width);
  }
</script>

<section class="max-w-lg py-3">
  <h1 class="text-lg font-semibold">Map settings</h1>
  <div class="mt-3 flex flex-wrap items-center gap-2 text-sm">
    <label for="map-tooltip-width">Tooltip width</label>
    <input id="map-tooltip-width" type="number" min={minimumTooltipWidth} step="1" value={width}
      class="w-24 rounded-md border border-neutral-700 bg-neutral-900 px-2 py-1.5" on:change={changeWidth} />
    <span class="text-neutral-400">px</span>
  </div>
  <div class="mt-5 border-t border-neutral-700 pt-3">
    <h2 class="font-semibold">Legacy</h2>
    <label class="mt-2 flex items-center gap-2 text-sm">
      <input type="checkbox" checked={legacyScale} class="accent-neutral-400" on:change={(event) => {
        legacyScale = event.currentTarget.checked;
        writeLegacyHeatmapScale(legacyScale);
      }} />
      Global heatmap scale
    </label>
  </div>
</section>
