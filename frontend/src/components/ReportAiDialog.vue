<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import request from '@/api/request'

const props = defineProps({
  modelValue: Boolean,
  reportNo: { type: String, default: '' }
})
const emit = defineEmits(['update:modelValue'])

const analysis = ref(null)
const loading = ref(false)
const saving = ref(false)
const decision = ref('')
const opinion = ref('')
const error = ref('')
const endpoint = computed(() => '/reports/' + encodeURIComponent(props.reportNo) + '/ai')
const decisions = {
  CONFIRMED: '确认分析结果',
  NEEDS_CORRECTION: '需补查或更正',
  DISMISSED: '不采纳分析结果'
}
const integrity = {
  PASS: '已通过存证校验',
  FAIL: '存证校验未通过',
  NOT_APPLICABLE: '当前状态不适用存证校验'
}

let generation = 0
async function load() {
  const current = ++generation
  analysis.value = null
  decision.value = ''
  opinion.value = ''
  error.value = ''
  loading.value = true
  try {
    const result = await request.get(endpoint.value)
    if (generation === current) analysis.value = result
  } catch {
    if (generation === current) error.value = '分析加载失败，请重试。'
  } finally {
    if (generation === current) loading.value = false
  }
}

watch(() => [props.modelValue, props.reportNo], ([open, reportNo]) => {
  if (open && reportNo) load()
  else generation += 1
}, { immediate: true })

async function saveReview() {
  if (saving.value || !analysis.value || !decision.value || !opinion.value.trim()) return
  const current = generation
  saving.value = true
  try {
    const review = await request.post(endpoint.value + '/review', {
      assessmentId: analysis.value.assessmentId,
      decision: decision.value,
      opinion: opinion.value.trim()
    })
    if (generation === current) {
      analysis.value.review = review
      decision.value = ''
      opinion.value = ''
      ElMessage.success('人工复核已记录')
    }
  } catch {
    // Keep the unsaved opinion available when the request fails.
  } finally {
    saving.value = false
  }
}

function yuan(value) {
  return Number(value).toLocaleString('zh-CN') + ' 元'
}
</script>

<template>
  <el-dialog :model-value="modelValue" @update:model-value="emit('update:modelValue', $event)"
    title="AI 报告分析与人工复核" width="min(900px, 94vw)" destroy-on-close append-to-body>
    <div v-loading="loading" class="analysis">
      <el-alert v-if="error" :title="error" type="error" :closable="false" />
      <template v-if="analysis">
        <h3>缺陷与维修项</h3>
        <el-table :data="analysis.extractions" empty-text="未从当前记录提取到缺陷或维修项">
          <el-table-column prop="type" label="类型" width="88" />
          <el-table-column prop="item" label="来源" min-width="145" />
          <el-table-column prop="excerpt" label="原文" min-width="155" />
          <el-table-column label="识别依据" min-width="135">
            <template #default="{ row }">{{ row.evidence.join('、') }}</template>
          </el-table-column>
        </el-table>

        <h3>残值预测</h3>
        <p v-if="analysis.estimate.yuan != null">
          预测 <strong>{{ yuan(analysis.estimate.yuan) }}</strong>
          <el-tag size="small" type="info">{{ analysis.estimate.source }}</el-tag>
        </p>
        <p v-else>无法预测</p>
        <p v-if="analysis.estimate.source === '课程模拟样本'" class="muted">模拟数据估算，仅用于课程演示。</p>
        <ul v-if="analysis.estimate.limitations.length" class="muted">
          <li v-for="note in analysis.estimate.limitations" :key="note">{{ note }}</li>
        </ul>
        <el-table v-if="analysis.estimate.contributions.length" :data="analysis.estimate.contributions" size="small">
          <el-table-column prop="feature" label="特征" width="110" />
          <el-table-column prop="value" label="输入" min-width="120" />
          <el-table-column label="对预测值的贡献" min-width="135">
            <template #default="{ row }">{{ row.yuan > 0 ? '+' : '' }}{{ yuan(row.yuan) }}</template>
          </el-table-column>
        </el-table>

        <h3>报告异常</h3>
        <p>{{ integrity[analysis.integrity] }}</p>
        <el-table :data="analysis.findings" empty-text="本次检查未发现异常">
          <el-table-column prop="type" label="类型" width="100" />
          <el-table-column prop="field" label="字段" min-width="130" />
          <el-table-column prop="explanation" label="说明" min-width="220" />
        </el-table>

        <h3>人工复核</h3>
        <el-alert v-if="analysis.review" :type="analysis.review.stale ? 'warning' : 'info'" :closable="false"
          :title="analysis.review.stale ? '分析依据已变化，上次复核仅供参考' : '最近一次复核'"
          :description="decisions[analysis.review.decision] + ' · ' + analysis.review.reviewer + ' · '
            + (analysis.review.reviewedAt || '').replace('T', ' ') + ' · ' + analysis.review.opinion" />
        <el-form label-position="top" class="review-form">
          <el-form-item label="复核结论">
            <el-select v-model="decision" placeholder="请选择结论">
              <el-option v-for="(label, value) in decisions" :key="value" :label="label" :value="value" />
            </el-select>
          </el-form-item>
          <el-form-item label="复核意见">
            <el-input v-model="opinion" type="textarea" :rows="2" maxlength="500" show-word-limit />
          </el-form-item>
          <p class="muted">复核意见写入审计日志。报告签发或更正仍通过审批待办处理。</p>
        </el-form>
      </template>
    </div>
    <template #footer>
      <el-button :disabled="loading || saving" @click="load">重新分析</el-button>
      <el-button type="primary" :loading="saving" :disabled="loading || !analysis || !decision || !opinion.trim()"
        @click="saveReview">保存人工复核</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.analysis { min-height: 48px; }
.analysis h3 { font-size: 16px; margin: 20px 0 8px; }
.analysis h3:first-child { margin-top: 0; }
.review-form { margin-top: 12px; }
.muted { color: var(--el-text-color-secondary); }
</style>
