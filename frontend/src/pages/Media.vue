<script setup>
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { http } from '../api/http'
import { toast } from '../utils/toast'
import LoadingBlock from '../components/LoadingBlock.vue'
import EmptyState from '../components/EmptyState.vue'
import Pagination from '../components/Pagination.vue'
import Modal from '../components/Modal.vue'
import MediaPlayer from '../components/MediaPlayer.vue'
import { fmtBytes, fmtTime, copyText } from '../utils/format'

const router = useRouter()
const CATS = [
  { key: 'recordings', label: '录制原始' },
  { key: 'clips', label: '片段' },
  { key: 'subtitles', label: '字幕' },
  { key: 'covers', label: '封面' },
  { key: 'works', label: '成片' },
]
const cat = ref('recordings')
const files = ref([])
const total = ref(0)
const page = ref(1)
const size = 15
const loading = ref(true)
const stats = ref(null)
const cleanupModal = ref(false)
const cleaning = ref(false)

// 勾选 + 批量删除（按当前分类）。没勾选时按钮就是"删本分类全部"，范围由后端按全表算，不受分页限制
const selected = ref(new Set())
const delModal = ref(false)
const delForce = ref(false)
const deleting = ref(false)
const delAll = computed(() => selected.value.size === 0)
const delCount = computed(() => delAll.value ? total.value : selected.value.size)
const delBytes = computed(() => delAll.value ? (CAT_BYTES[cat.value] && stats.value ? stats.value[CAT_BYTES[cat.value]] : 0) : selectedBytes.value)
// 删除影响预览：勾选 N 行实际会连带删掉多少片段/作品（后端 /media/delete-impact 算好了再显示）
const impact = ref(null)
const CAT_LABEL = { recordings: '原始录制', clips: '片段', subtitles: '字幕', covers: '封面', works: '成片' }
// 「删除本分类全部」按钮上先给个体积估计（来自 /media/stats，确认框里的才是精确值）
const CAT_BYTES = { recordings: 'recordings_bytes', works: 'works_bytes', subtitles: 'subtitles_bytes', covers: 'covers_bytes' }
const selectedBytes = computed(() => files.value.reduce((s, f) => selected.value.has(f.ref?.id) ? s + (f.size_bytes || 0) : s, 0))
// 预览里"会被连带删掉的作品数"：已发布的在不勾强制时受保护，不计入
const impactWorkCount = computed(() => {
  if (!impact.value) return 0
  const pub = delForce.value ? 0 : (impact.value.published_works || 0)
  return Math.max(0, (impact.value.works || 0) - pub)
})
const allChecked = computed(() => files.value.length > 0 && files.value.every(f => f.ref && selected.value.has(f.ref.id)))
function toggleCheck(id) { const s = new Set(selected.value); s.has(id) ? s.delete(id) : s.add(id); selected.value = s }
function toggleAll() { selected.value = allChecked.value ? new Set() : new Set(files.value.filter(f => f.ref).map(f => f.ref.id)) }
function clearSelection() { selected.value = new Set() }
function askDelete() { if (!delCount.value) return; delForce.value = false; impact.value = null; delModal.value = true; loadImpact() }
async function loadImpact() {
  try {
    impact.value = await http.post('/media/delete-impact',
      { category: cat.value, ids: [...selected.value], all: delAll.value }, { silent: true })
  } catch { impact.value = null }
}
async function doDelete() {
  deleting.value = true
  try {
    const d = await http.post('/media/delete',
      { category: cat.value, ids: [...selected.value], all: delAll.value, force: delForce.value })
    const mb = d?.freed_bytes ? (d.freed_bytes / 1048576).toFixed(1) : '0'
    let msg = `已删除 ${d?.removed ?? 0} 项，回收 ${mb} MB`
    if (d?.removed_works) msg += `（含 ${d.removed_works} 个作品）`
    if (d?.skipped_published) msg += `；${d.skipped_published} 项因已发布被跳过（勾选"强制"可删本地记录）`
    toast.success(msg)
    delModal.value = false
    clearSelection()
    load(true); loadStats()
  } catch { /* http 已 toast */ } finally { deleting.value = false }
}

async function load(silent = false) {
  try {
    const d = await http.get('/media', { category: cat.value, page: page.value, size }, { silent })
    files.value = d.list
    total.value = d.total
  } catch { if (!silent) toast.error('加载素材失败') } finally { loading.value = false }
}
async function loadStats() {
  try { stats.value = await http.get('/media/stats', null, { silent: true }) } catch { stats.value = null }
}
function switchCat(k) { cat.value = k; page.value = 1; clearSelection(); load() }
function goPage(p) { page.value = p; clearSelection(); load(true) }

const statRows = computed(() => {
  if (!stats.value) return []
  const t = stats.value.total_bytes || 1
  return [
    { label: '录制原始', bytes: stats.value.recordings_bytes },
    { label: '成片', bytes: stats.value.works_bytes },
    { label: '字幕', bytes: stats.value.subtitles_bytes },
    { label: '封面', bytes: stats.value.covers_bytes },
  ].map(r => ({ ...r, pct: Math.round((r.bytes / t) * 100) }))
})

const REF_LINKS = { session: '/recordings', work: '/works', clip: '/clips' }
function gotoRef(ref_) {
  const link = REF_LINKS[ref_?.type]
  if (link) router.push({ path: link, query: ref_.type === 'session' ? { sessionId: ref_.id } : {} })
}

async function copyPath(p) { (await copyText(p)) ? toast.success('路径已复制') : toast.error('复制失败') }

// 按当前分类映射到 /api/media/stream 的资源类型
const playFile = ref(null) // { type, id, label }
const PLAY_TYPE = { recordings: 'session', works: 'work', covers: 'cover', clips: 'clip' }
function play(f) {
  const t = PLAY_TYPE[cat.value]
  if (!t || !f.ref) return toast.error('该分类文件暂不支持预览')
  playFile.value = { type: t, id: f.ref.id, label: f.name || '预览' }
}

// 清理预览：先问后端"会清掉哪些、能回收多少"，确认框里显示真实数字，再一点击穿执行
const cleanupPreview = ref(null)
const applying = ref(false)
async function openCleanup() {
  cleanupModal.value = true
  cleanupPreview.value = null
  cleaning.value = true
  try {
    cleanupPreview.value = await http.post('/media/cleanup', { dry_run: true }, { silent: true })
  } catch { cleanupPreview.value = null } finally { cleaning.value = false }
}
async function doCleanup() {
  applying.value = true
  try {
    const d = await http.post('/media/cleanup', { dry_run: false })
    const gb = (d?.freed_bytes ? d.freed_bytes / 1073741824 : 0).toFixed(2)
    toast.success(`已清理 ${d?.removed_sessions ?? 0} 场已剪辑完的原始录制，回收 ${gb} GB`)
  } catch { /* http 已 toast */ } finally {
    applying.value = false
    cleanupModal.value = false
    load(true)
    loadStats()
  }
}

onMounted(() => { load(); loadStats() })
</script>

<template>
  <div class="media-page">
    <!-- FR-P8-02 存储统计 -->
    <div class="card stats-card" v-if="stats">
      <div class="section-head">
        <span class="card-title">存储占用</span>
        <span class="hint num">media 根目录 · 合计 {{ fmtBytes(stats.total_bytes) }}</span>
      </div>
      <div class="stat-rows">
        <div v-for="r in statRows" :key="r.label" class="stat-row">
          <span class="stat-label">{{ r.label }}</span>
          <div class="progress"><i :style="{ width: r.pct + '%' }"></i></div>
          <span class="num stat-bytes">{{ fmtBytes(r.bytes) }}</span>
        </div>
      </div>
    </div>

    <div class="filter-bar" style="margin-top: 16px">
      <div class="tabs">
        <button v-for="c in CATS" :key="c.key" :class="{ active: cat === c.key }" @click="switchCat(c.key)">{{ c.label }}</button>
      </div>
      <span style="flex: 1"></span>
      <button class="btn danger" :disabled="!delCount" @click="askDelete">{{ delAll ? '一键删除本分类全部' : '删除所选' }}（{{ delCount }}{{ delBytes ? ' · ' + fmtBytes(delBytes) : '' }}）</button>
      <button class="btn danger ghost" @click="openCleanup">清理已剪辑完的原始录制</button>
    </div>

    <LoadingBlock v-if="loading" />
    <EmptyState v-else-if="!files.length" icon="📁"
      :text="'该分类下暂无磁盘真实存在的文件。管线录制 / 成片 / 封面产出后会自动归档到这里。'" />

    <template v-else>
      <div class="card table-wrap">
        <table class="table">
          <thead><tr><th style="width: 34px"><input type="checkbox" :checked="allChecked" @change="toggleAll" /></th><th>名称</th><th>大小</th><th>创建时间</th><th>路径</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="(f, i) in files" :key="i">
              <td><input type="checkbox" :checked="f.ref && selected.has(f.ref.id)" :disabled="!f.ref" @change="toggleCheck(f.ref.id)" /></td>
              <td>{{ f.name || '--' }}</td>
              <td class="num muted">{{ f.size_bytes ? fmtBytes(f.size_bytes) : '—' }}</td>
              <td class="num muted">{{ fmtTime(f.created_at) }}</td>
              <td><span class="copyable trunc hint" style="max-width: 320px" :title="f.path + '（点击复制）'" @click="copyPath(f.path)">{{ f.path }}</span></td>
              <td>
                <button v-if="PLAY_TYPE[cat] && f.ref" class="btn sm" @click="play(f)">▶ 预览</button>
                <button v-if="f.ref" class="link-btn" @click="gotoRef(f.ref)">{{ f.ref.type }}#{{ f.ref.id }} →</button>
                <span v-if="!f.ref" class="hint">—</span>
              </td>
            </tr>
          </tbody>
        </table>
        <Pagination :total="total" :page="page" :size="size" @update:page="goPage" />
      </div>
    </template>

    <!-- 媒体播放/预览 -->
    <MediaPlayer v-if="playFile" :type="playFile.type" :id="playFile.id" :label="`预览 · ${playFile.label}`" @close="playFile = null" />

    <!-- 批量删除二次确认 -->
    <Modal v-if="delModal" title="删除确认" @close="delModal = false">
      <p style="margin-bottom: 8px">
        将删除<b>{{ delAll ? `本分类全部 ${delCount} 项（含翻页，不只当前页）` : `所选 ${delCount} 个` }}</b><b>{{ CAT_LABEL[cat] }}</b>文件，回收约 <b class="num">{{ fmtBytes(delBytes) }}</b>。此操作不可恢复。
      </p>
      <p v-if="impact" class="impact-line" :class="{ warn: impactWorkCount > 0 && delForce }">
        <template v-if="cat==='recordings'">
          <template v-if="!delForce">影响：原始录像文件删除后，会话记录、{{ impact.clips || 0 }} 个已分析片段、{{ impact.works || 0 }} 个作品<b>全部保留</b>（之后可对同一场录像重新分析）。</template>
          <template v-else>连带影响：这 {{ impact.sessions || 0 }} 场录像的 <b>{{ impact.clips || 0 }} 个片段</b>与它们生成的 <b>{{ impactWorkCount }} 个未发布作品</b>会一起删除{{ impact.published_works ? `（${impact.published_works} 个已发布作品保留）` : '' }}。</template>
        </template>
        <template v-else-if="cat==='clips'">连带影响：<b>{{ impact.clips || 0 }} 个片段</b>，以及它们生成的 <b>{{ impact.works || 0 }} 个作品</b>及成片/封面/字幕文件{{ impact.published_works ? `（其中 ${impact.published_works} 个已发布，未勾强制则保留）` : '' }}。</template>
        <template v-else-if="cat==='works'">连带影响：<b>{{ impact.works || 0 }} 个作品</b>的成片文件、封面、字幕与审核/发布记录{{ impact.published_works ? `（其中 ${impact.published_works} 个已发布，未勾强制则保留）` : '' }}。</template>
        <template v-else>仅删除所选文件本身，不影响任何记录。</template>
      </p>
      <p class="hint" style="margin-bottom: 10px">
        <template v-if="cat==='recordings'">默认只回收最大的原始录像占用：删磁盘文件 + 解除会话的文件引用，录制任务列表与片段分析结果都还在。确需彻底清掉这一场（含片段与作品）请勾选下面的强制项。</template>
        <template v-else-if="cat==='clips'">删除片段，并级联删除其生成的作品与成片/封面/字幕文件。</template>
        <template v-else-if="cat==='works'">删除作品，连带其成片/封面/字幕文件与审核/发布记录。</template>
        <template v-else-if="cat==='subtitles'">仅删除对应作品的字幕(.srt)源文件。</template>
        <template v-else-if="cat==='covers'">仅删除对应作品的封面图。</template>
      </p>
      <div v-if="cat==='clips' || cat==='works' || cat==='recordings'" class="check-line" style="margin-bottom: 10px">
        <label class="switch"><input type="checkbox" v-model="delForce" /><span class="track"></span></label>
        <span v-if="cat==='recordings'">强制：连带删除这些场录像的片段与未发布作品，并抹掉会话记录（不可恢复）</span>
        <span v-else>强制删除（含已发布作品，仅删本地记录，B 站稿件不受影响）</span>
      </div>
      <div class="modal-foot">
        <button class="btn ghost" @click="delModal = false">取消</button>
        <button class="btn danger" :disabled="deleting" @click="doDelete">{{ deleting ? '删除中…' : '确认删除' }}</button>
      </div>
    </Modal>

    <!-- 清理二次确认：数字来自后端 dry_run 预览（全表算，不受分页影响） -->
    <Modal v-if="cleanupModal" title="清理已剪辑完的原始录制" @close="cleanupModal = false">
      <LoadingBlock v-if="cleaning && !cleanupPreview" />
      <template v-else-if="cleanupPreview">
        <p style="margin-bottom: 8px">
          命中 <b class="num">{{ cleanupPreview.candidates ?? 0 }}</b> 场原始录制，可回收
          <b class="num">{{ fmtBytes(cleanupPreview.freed_bytes || 0) }}</b>。
          判定标准是这场录像<b>已经剪出过成片</b>（成片文件在磁盘上），不再要求已发布。
        </p>
        <p style="margin-bottom: 8px">
          只删磁盘上的原始 mp4：会话记录、片段分析结果、成片、审核与发布记录<b>全部保留</b>，录像列表照常能看，只是不再有源文件。
        </p>
        <p v-if="cleanupPreview.locked_works" class="impact-line warn" style="margin-bottom: 8px">
          注意：其中 <b>{{ cleanupPreview.locked_works }}</b> 支成片还停在待审片/待发布，删掉原始录制后<b>不能再用「保存并重剪」</b>（标题条、字幕、选段都要重烧），只能直接发布现有成片。
        </p>
        <p class="hint" style="margin-bottom: 10px">
          保留不动：尚未剪出成片 <b class="num">{{ cleanupPreview.kept_unclipped ?? 0 }}</b> 场、正在录制 <b class="num">{{ cleanupPreview.kept_recording ?? 0 }}</b> 场。
        </p>
        <div class="clean-list">
          <div v-if="!(cleanupPreview.items || []).length" class="hint">没有可清理的原始录制</div>
          <div v-for="(it, i) in cleanupPreview.items || []" :key="i" class="clean-item">
            <span class="trunc">{{ it.path }}</span><span class="num hint">{{ fmtBytes(it.size_bytes) }}</span>
          </div>
          <div v-if="(cleanupPreview.candidates || 0) > (cleanupPreview.items || []).length" class="hint">
            … 等共 {{ cleanupPreview.candidates }} 场
          </div>
        </div>
      </template>
      <p v-else class="hint" style="margin-bottom: 10px">预览失败，请重试（后端未返回清理清单）。</p>
      <div class="modal-foot">
        <button class="btn ghost" @click="cleanupModal = false">取消</button>
        <button class="btn danger" :disabled="cleaning || applying || !(cleanupPreview && cleanupPreview.candidates)" @click="doCleanup">
          {{ applying ? '清理中…' : `确认清理（${cleanupPreview?.candidates ?? 0} 场 · ${fmtBytes((cleanupPreview?.freed_bytes) || 0)}）` }}
        </button>
      </div>
    </Modal>
  </div>
</template>

<style scoped>
.media-page { display: flex; flex-direction: column; }
.stats-card { padding: 18px 22px; }
.stat-rows { display: flex; flex-direction: column; gap: 10px; }
.stat-row { display: flex; align-items: center; gap: 14px; }
.stat-label { width: 76px; font-size: 12.5px; color: var(--text-2); flex: none; }
.stat-row .progress { flex: 1; }
.stat-bytes { width: 90px; text-align: right; font-size: 12.5px; flex: none; }
.table-wrap { padding: 6px 14px 14px; overflow-x: auto; }
.clean-list { background: #0a0a0e; border: var(--border); border-radius: 10px; padding: 10px 14px; max-height: 200px; overflow-y: auto; font-size: 12px; }
.clean-item { display: flex; justify-content: space-between; gap: 12px; padding: 4px 0; border-bottom: 1px dashed rgba(255,255,255,.05); color: var(--text-2); }
.clean-item .trunc { max-width: 380px; }
.impact-line { font-size: 13px; color: var(--text-2); margin-bottom: 8px; }
.impact-line.warn { color: #ff8f8f; }
</style>
