<script lang="ts">
  export let title: string;
  export let open = false;
</script>

<details bind:open>
  <summary class="font-semibold text-neutral-100">{title}</summary>
  {#if open}
    <div class="mt-1 pl-3"><slot /></div>
  {/if}
</details>
