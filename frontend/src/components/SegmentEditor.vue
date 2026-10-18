<script setup>
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { http } from '../api/http'
import { toast } from '../utils/toast'
import { fmtDuration } from '../utils/format'
import LoadingBlock from './LoadingBlock.vue'

/**
 * 剪辑工作台的手动截取面板。区间一律是**原始录像的绝对秒**，与后端 work.reel_segments 同语义。
 *
 * 刻意不做"每改一次就重剪"：一次多段拼接要重编码 6~12 分钟，所以这里只负责把点标完，
 * 由她主动点「保存并重剪」。标选段时直接在原片播放器上定位预览，不等渲染。
 */
const props = defineProps({ workId: { type: Number, required: true } })
const emit = defineEmits(['saved'])

const MIN_SEC = 2

const loading = ref(true)
const saving = ref(false)
const info = ref(null)
const ranges = ref([])      // 她标出来的段落（only 时=要保留的，exclude 时=要剪掉的）
const mode = ref('only')    // all 保留全部 | only 只保留 | exclude 剪掉
const inAt = ref(null)
const outAt = ref(null)
const cursor = ref(0)
const dragTo = ref(null)
const video = ref(null)
const bar = ref(null)

const streamUrl = computed(() => info.value?.session_id
  ? `/api/media/stream?type=session&id=${info.value.session_id}` : '')
const duration = computed(() => info.value?.duration_sec || 0)
const editable = computed(() => !!info.value?.editable)
const baseRange = computed(() => info.value?.default_segments?.[0] || [0, duration.value])

/** 与后端 SegmentSpec.normalize 同规则：排序后合并重叠/相接，预览才和落库结果一致 */
function merge(list) {
  const valid = list.filter(r => r[1] - r[0] >= MIN_SEC).map(r => [r[0], r[1]]).sort((a, b) => a[0] - b[0])
  const out = []
  for (const r of valid) {
    const last = out.length ? out[out.length - 1] : null
    if (last && r[0] <= last[1]) last[1] = Math.max(last[1], r[1])
    else out.push([r[0], r[1]])
  }
  return out
}

function complement(cuts, base) {
  const clamped = merge(cuts.map(r => [
    Math.max(base[0], Math.min(base[1], r[0])),
    Math.max(base[0], Math.min(base[1], r[1])),
  ]))
  const out = []
  let cur = base[0]
  for (const [s, e] of clamped) {
    if (s > cur) out.push([cur, s])
    cur = Math.max(cur, e)
    if (cur >= base[1]) break
  }
  if (cur < base[1]) out.push([cur, base[1]])
  return out.filter(r => r[1] - r[0] >= MIN_SEC)
}

/** 真正会出现在成片里的段落（exclude 是补集，all 是整条） */
const effective = computed(() => {
  if (!info.value) return []
  if (mode.value === 'all') return [baseRange.value]
  if (mode.value === 'exclude') return complement(ranges.value, baseRange.value)
  return merge(ranges.value)
})
const totalSec = computed(() => effective.value.reduce((a, r) => a + Math.max(0, r[1] - r[0]), 0))
const multi = computed(() => effective.value.length > 1)

const pct = (sec) => duration.value ? Math.min(100, Math.max(0, sec / duration.value * 100)) : 0

async function load() {
  loading.value = true
  try {
    const d = await http.get(`/works/${props.workId}/segments`)
    info.value = d
    ranges.value = d.mode === 'all' ? [] : d.segments.map(r => [r[0], r[1]])
    mode.value = d.mode === 'all' ? 'all' : 'only'
    if (!d.session_id) toast.error('找不到这一支稿件的原始录像，无法截取')
  } catch { /* http 已 toast */ } finally { loading.value = false }
}

function seek(sec) {
  if (video.value && duration.value) video.value.currentTime = sec
}
function onTime() { if (video.value) cursor.value = video.value.currentTime }

function posToSec(ev) {
  const rect = bar.value.getBoundingClientRect()
  const ratio = Math.min(1, Math.max(0, (ev.clientX - rect.left) / rect.width))
  return Math.round(ratio * duration.value)
}
function onDown(ev) {
  if (!editable.value || !duration.value) return
  const s = posToSec(ev)
  dragTo.value = s
  inAt.value = s
  outAt.value = s
  seek(s)
  window.addEventListener('mousemove', onMove)
  window.addEventListener('mouseup', onUp)
}
function onMove(ev) {
  if (dragTo.value == null || !bar.value) return
  const rect = bar.value.getBoundingClientRect()
  const ratio = Math.min(1, Math.max(0, (ev.clientX - rect.left) / rect.width))
  outAt.value = Math.round(ratio * duration.value)
}
function onUp() {
  window.removeEventListener('mousemove', onMove)
  window.removeEventListener('mouseup', onUp)
  dragTo.value = null
  // 单击只是定位：别把它当成一段 0 秒的选区
  if (inAt.value != null && outAt.value != null && Math.abs(outAt.value - inAt.value) < MIN_SEC) {
    outAt.value = inAt.value
  }
}

function setIn() { inAt.value = Math.floor(cursor.value) }
function setOut() { outAt.value = Math.ceil(cursor.value) }

function addRange() {
  if (inAt.value == null || outAt.value == null) return toast.error('先在时间轴上拖一段，或点「入点」「出点」')
  const s = Math.min(inAt.value, outAt.value)
  const e = Math.max(inAt.value, outAt.value)
  if (e - s < MIN_SEC) return toast.error(`每段至少 ${MIN_SEC} 秒`)
  if (e > duration.value) return toast.error('出点超出录像时长')
  ranges.value = merge([...ranges.value, [s, e]])
  inAt.value = null
  outAt.value = null
}
function dropRange(i) { ranges.value = ranges.value.filter((_, idx) => idx !== i) }
function clearRanges() { ranges.value = []; inAt.value = null; outAt.value = null }
function jumpTo(r) { seek(r[0]) }

async function save(render = false) {
  saving.value = true
  try {
    const body = { mode: mode.value, render }
    if (mode.value === 'only') body.segments = ranges.value
    if (mode.value === 'exclude') body.cut = ranges.value
    if (mode.value !== 'all' && !ranges.value.length) return toast.error('还没有标出任何段落')
    const d = await http.put(`/works/${props.workId}/segments`, body)
    info.value = d
    ranges.value = d.mode === 'all' ? [] : d.segments.map(r => [r[0], r[1]])
    mode.value = d.mode === 'all' ? 'all' : 'only'
    toast.success(render
      ? (multi.value ? '选段已保存，多段拼接需重编码，约 6~12 分钟后可回放' : '选段已保存，无损剪切几秒就好，稍后可回放')
      : '选段已保存（尚未重剪，回放看到的仍是旧成片）')
    emit('saved', d)
  } catch { /* http 已 toast */ } finally { saving.value = false }
}

onMounted(load)
onUnmounted(() => {
  window.removeEventListener('mousemove', onMove)
  window.removeEventListener('mouseup', onUp)
})
defineExpose({ reload: load })
</script>

<template>
  <div class="seg-editor">
    <LoadingBlock v-if="loading" />
    <div v-else-if="!info" class="hint">选段信息加载失败，关闭弹窗重开试试</div>
    <template v-else>
      <div v-if="!editable" class="lock-tip">
        🔒 {{ info.lock_reason }}
        <span class="hint">（通过之前可以一直改，通过后即锁定）</span>
      </div>

      <div class="player-wrap" v-if="streamUrl">
        <video ref="video" class="player" controls preload="metadata" :src="streamUrl" @timeupdate="onTime"></video>
      </div>
      <div v-else class="lock-tip">原始录像文件不在素材库里，无法预览和截取</div>

      <div class="bar" ref="bar" :class="{ disabled: !editable }" @mousedown.prevent="onDown">
        <i v-for="(r, i) in effective" :key="'k' + i" class="keep"
           :style="{ left: pct(r[0]) + '%', width: (pct(r[1]) - pct(r[0])) + '%' }"></i>
        <template v-if="mode === 'exclude'">
          <i v-for="(r, i) in ranges" :key="'c' + i" class="cut"
             :style="{ left: pct(Math.min(r[0], r[1])) + '%', width: Math.abs(pct(r[1]) - pct(r[0])) + '%' }"></i>
        </template>
        <i v-if="inAt != null && outAt != null && outAt !== inAt" class="pending"
           :style="{ left: pct(Math.min(inAt, outAt)) + '%', width: Math.abs(pct(outAt) - pct(inAt)) + '%' }"></i>
        <i class="head" :style="{ left: pct(cursor) + '%' }"></i>
      </div>

      <div class="row">
        <span class="num t">{{ fmtDuration(cursor) }} / {{ fmtDuration(duration) }}</span>
        <span v-if="inAt != null && outAt != null" class="hint">
          待加入：{{ fmtDuration(Math.min(inAt, outAt)) }} – {{ fmtDuration(Math.max(inAt, outAt)) }}
          （{{ Math.abs(outAt - inAt) }} 秒）
        </span>
        <span v-else class="hint">在时间轴上按住拖动即可圈一段；单击只是定位</span>
      </div>

      <div class="row btns">
        <button class="btn sm" :disabled="!editable" @click="setIn">入点＝当前画面</button>
        <button class="btn sm" :disabled="!editable" @click="setOut">出点＝当前画面</button>
        <button class="btn sm primary" :disabled="!editable" @click="addRange">＋ 加一段</button>
        <button class="btn sm ghost" :disabled="!editable || !ranges.length" @click="clearRanges">清空标记</button>
      </div>

      <div class="modes">
        <label class="radio"><input type="radio" value="all" v-model="mode" :disabled="!editable" /><span>保留全部（不剪）</span></label>
        <label class="radio"><input type="radio" value="only" v-model="mode" :disabled="!editable" /><span>只保留我标记的片段</span></label>
        <label class="radio"><input type="radio" value="exclude" v-model="mode" :disabled="!editable" /><span>剪掉我标记的片段（删中间一段）</span></label>
      </div>

      <div v-if="ranges.length" class="seg-list">
        <div v-for="(r, i) in ranges" :key="i" class="seg-row">
          <span class="idx num">#{{ i + 1 }}</span>
          <button class="link" @click="jumpTo(r)">{{ fmtDuration(r[0]) }} – {{ fmtDuration(r[1]) }}</button>
          <span class="hint num">{{ r[1] - r[0] }} 秒</span>
          <span class="flex"></span>
          <button class="btn xs ghost danger" :disabled="!editable" @click="dropRange(i)">删除</button>
        </div>
      </div>

      <div class="summary">
        <span class="num"><b>{{ effective.length }}</b> 段 · 选中 <b>{{ fmtDuration(totalSec) }}</b></span>
        <span v-if="info.needs_rerender" class="badge amber">选段已改，当前成片仍是旧的（{{ fmtDuration(info.output_duration_sec) }}）</span>
      </div>
      <div class="hint cost">
        <template v-if="!multi">只有一段时按<b>无损流拷贝</b>出片，几秒就好，字幕照常烧。</template>
        <template v-else>多段要<b>重新编码拼接</b>：25 分钟成片实测 6~12 分钟，且<b>不烧字幕</b>（与高光集锦一致）。建议把要切的点都标完再重剪一次。</template>
      </div>

      <div class="row btns save">
        <button class="btn" :disabled="!editable || saving" @click="save(false)">{{ saving ? '保存中…' : '保存选段' }}</button>
        <button class="btn primary" :disabled="!editable || saving" @click="save(true)">保存并重剪成片</button>
      </div>
    </template>
  </div>
</template>

<style scoped>
.seg-editor { display: flex; flex-direction: column; gap: 8px; }
.lock-tip { font-size: 12px; color: #f0b866; background: rgba(240,184,102,.08); border: 1px solid rgba(240,184,102,.25); padding: 6px 8px; border-radius: 8px; }
.player-wrap { background: #000; border-radius: 8px; overflow: hidden; }
.player { width: 100%; max-height: 260px; display: block; background: #000; }
.bar { position: relative; height: 26px; border-radius: 6px; background: var(--surface-3, #1c2030); border: var(--border, 1px solid #2a2f45); cursor: crosshair; overflow: hidden; }
.bar.disabled { cursor: not-allowed; opacity: .55; }
.bar i { position: absolute; top: 0; height: 100%; pointer-events: none; }
.keep { background: rgba(64, 190, 130, .42); border-left: 1px solid rgba(64, 190, 130, .9); border-right: 1px solid rgba(64, 190, 130, .9); }
.cut { background: repeating-linear-gradient(45deg, rgba(232,93,93,.5), rgba(232,93,93,.5) 4px, rgba(232,93,93,.22) 4px, rgba(232,93,93,.22) 8px); }
.pending { background: rgba(240, 200, 90, .35); border-left: 1px solid #f0c85a; border-right: 1px solid #f0c85a; }
.head { width: 2px; background: #fff; box-shadow: 0 0 4px rgba(255,255,255,.7); }
.row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.btns .btn { flex: none; }
.t { font-size: 12px; color: var(--text-2, #aab); }
.modes { display: flex; gap: 14px; flex-wrap: wrap; }
.radio { display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; cursor: pointer; }
.radio input { accent-color: #35b8cc; }
.seg-list { max-height: 132px; overflow-y: auto; border: var(--border, 1px solid #2a2f45); border-radius: 8px; padding: 4px; display: flex; flex-direction: column; gap: 2px; }
.seg-row { display: flex; align-items: center; gap: 8px; font-size: 12px; padding: 2px 4px; border-radius: 6px; }
.seg-row:hover { background: rgba(255,255,255,.04); }
.idx { color: var(--text-3, #778); width: 26px; }
.link { background: none; border: none; color: #6fd0e0; cursor: pointer; padding: 0; font-size: 12px; }
.link:hover { text-decoration: underline; }
.flex { flex: 1; }
.summary { display: flex; align-items: center; gap: 10px; font-size: 12.5px; flex-wrap: wrap; }
.cost { font-size: 11.5px; line-height: 1.6; }
.save { justify-content: flex-end; }
.badge.amber { background: rgba(240,184,102,.14); color: #f0b866; padding: 1px 8px; border-radius: 999px; font-size: 11px; }
.btn.xs { padding: 1px 8px; font-size: 11px; }
</style>
