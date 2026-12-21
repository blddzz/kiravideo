<script setup lang="ts">
import { RouterLink } from 'vue-router'
</script>

<template>
  <section class="empty panel">
    <span class="eyebrow">404</span>
    <h1>页面走丢了</h1>
    <RouterLink to="/" class="button button-primary">回到发现页</RouterLink>
  </section>
</template>
