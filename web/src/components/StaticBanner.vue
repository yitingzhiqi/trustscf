<script setup lang="ts">
import fixtures from '../static/fixtures.json'

const recordedOn = fixtures.recordedAt.slice(0, 10)
</script>

<template>
  <div
    class="static-banner"
    data-test="static-banner"
    role="note"
  >
    <strong>静态演示</strong>
    页面回放 {{ recordedOn }} 用真实后端录制的接口返回：不连接任何服务，风控 Agent 和文档问答不会调用千问，只能按录制的故事和示例问题操作；「后台管理」页用的是虚构的示例数据。
    完整环境用仓库里的 <code>make demo-web</code> 启动，见
    <a
      href="https://github.com/yitingzhiqi/trustscf"
      target="_blank"
      rel="noopener"
    >GitHub</a>
    与
    <a
      href="https://youtu.be/HVVjD4-uU7Y"
      target="_blank"
      rel="noopener"
    >演示视频</a>；接口说明见
    <a
      href="https://yitingzhiqi.github.io/trustscf/api-docs/"
      target="_blank"
      rel="noopener"
    >在线接口文档</a>。
  </div>
</template>

<style scoped>
.static-banner {
  background: #fdf6ec;
  border-bottom: 1px solid #f3d19e;
  color: #6b4a12;
  font-size: 13px;
  line-height: 1.6;
  padding: 6px 16px;
}
.static-banner strong { margin-right: 6px; }
</style>
