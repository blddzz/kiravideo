<script setup lang="ts">
import { ref } from 'vue'
import { Film } from '@lucide/vue'

defineProps<{ videoId: number; subtitleReady: boolean }>()
const unavailable = ref(false)
</script>

<template>
  <div class="video-cover">
    <Film aria-hidden="true" :size="32" :stroke-width="1.3" />
    <img v-if="!unavailable" :src="`/api/videos/${videoId}/cover`" alt="" loading="lazy" decoding="async"
      @error="unavailable = true">
    <span v-if="subtitleReady" class="cover-label">有字幕</span>
  </div>
</template>
