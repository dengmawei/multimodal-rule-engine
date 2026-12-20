<script setup>
defineProps({name:String});
const paths={
 home:'M3 10 12 3 21 10V21H15V14H9V21H3Z',
 ingress:'M3 4H15V8 M3 20H15V16 M2 12H22 M18 8L22 12 18 16',
 assets:'M9 2H15V8H9Z M12 8V12 M5 16V12H19V16 M2 16H8V22H2Z M16 16H22V22H16Z',
 space:'M3 7 12 2 21 7 12 12Z M3 12 12 17 21 12 M3 17 12 22 21 17',
 logout:'M10 3H4V21H10 M9 12H22 M17 7L22 12 17 17',
 back:'M20 12H4 M10 6 4 12 10 18',
 menu:'M3 5H21 M3 12H21 M3 19H21',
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
