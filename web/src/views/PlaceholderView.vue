<script setup lang="ts">
defineProps<{ title: string, task: string }>()
</script>

<template>
  <div>
    <h2>{{ title }}</h2>
    <el-empty :description="`本页由 ${task} 实现`" />
  </div>
</template>
