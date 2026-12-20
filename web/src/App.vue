<script setup lang="ts">
import { defineAsyncComponent } from 'vue'
import { STATIC_DEMO } from './static/mode'

// Only the static build loads the banner (and with it the recording's date).
const StaticBanner = STATIC_DEMO ? defineAsyncComponent(() => import('./components/StaticBanner.vue')) : null
</script>

<template>
  <StaticBanner v-if="StaticBanner" />
  <router-view />
</template>
