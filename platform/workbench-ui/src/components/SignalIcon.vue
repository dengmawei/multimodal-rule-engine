<script setup>
defineProps({name:String});
const paths={
 graph:'M3 3h6v6H3z M15 15h6v6h-6z M15 3h6v6h-6z M9 6h6 M12 6v10q0 2 3 2',
 box:'M12 2 2 7.5v10L12 23l10-5.5v-10L12 2 M2 7.5 12 13l10-5.5 M12 13v10 M7 5l10 5.5',
 debug:'M8 3h8 M10 3v6L4 19q-1 2 2 2h12q3 0 2-2L14 9V3 M7 14h10',
 run:'M2 12h5l3-9 4 18 3-9h5',
 upload:'M4 15v5h16v-5 M12 16V3 M6 9l6-6 6 6',
 node:'M7 6h10v12H7z M2 12h5 M17 12h5 M10 3v3 M14 3v3 M10 18v3 M14 18v3',
 tune:'M3 6h4m4 0h10M3 12h11m4 0h3M3 18h6m4 0h8M7 4h4v4H7zM14 10h4v4h-4zM9 16h4v4H9z',
 arrow:'M4 12h16m-6-6 6 6-6 6'
};
</script>
<template><svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path :d="paths[name]"/></svg></template>