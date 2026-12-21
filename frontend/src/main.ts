import { createApp } from 'vue'
import { createRouter, createWebHistory } from 'vue-router'
import App from './App.vue'
import './style.css'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', name: 'catalog', component: () => import('./pages/CatalogPage.vue') },
    { path: '/login', name: 'login', component: () => import('./pages/AuthPage.vue') },
    { path: '/register', name: 'register', component: () => import('./pages/AuthPage.vue') },
    { path: '/submit', name: 'submit', component: () => import('./pages/SubmitPage.vue') },
    { path: '/studio', name: 'studio', component: () => import('./pages/StudioPage.vue') },
    { path: '/studio/:id(\\d+)/upload', name: 'upload', component: () => import('./pages/UploadPage.vue') },
    { path: '/videos/:id(\\d+)', name: 'video', component: () => import('./pages/VideoPage.vue') },
    { path: '/:pathMatch(.*)*', component: () => import('./pages/NotFoundPage.vue') },
  ],
  scrollBehavior(_to, _from, saved) {
    return saved ?? { top: 0 }
  },
})

createApp(App).use(router).mount('#app')
