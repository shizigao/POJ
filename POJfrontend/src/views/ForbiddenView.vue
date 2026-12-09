<script setup lang="ts">
import { RouterLink } from 'vue-router'
</script>

<template>
    <section class="panel" aria-labelledby="forbidden-title">
        <h1 id="forbidden-title">没有访问权限</h1>
        <p>题目管理需要管理员账号。</p>
        <RouterLink :to="{ name: 'problems' }">返回题库</RouterLink>
    </section>
</template>