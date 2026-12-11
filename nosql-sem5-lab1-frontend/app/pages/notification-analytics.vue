<script setup lang="ts">
import PageHeader from '~/components/ui/PageHeader.vue'
import StatePanel from '~/components/ui/StatePanel.vue'
import type { NotificationHistoryPage, NotificationReadAnalytics, RecipientNotificationsPage } from '~/types/api'

definePageMeta({ layout: 'dashboard', middleware: ['auth', 'admin'], title: 'Аналитика уведомлений' })

const api = useApi()
const periods = [7, 30, 90]
const days = ref(30)
const result = ref<NotificationReadAnalytics | null>(null)
const loading = ref(true)
const error = ref('')
let latestRequest = 0

const username = ref('')
const searchedUsername = ref('')
const recipientNotifications = ref<RecipientNotificationsPage | null>(null)
const selectedId = ref('')
const history = ref<NotificationHistoryPage | null>(null)
const historyPanel = ref<HTMLElement | null>(null)
const historyLoading = ref(false)
const historyError = ref('')
const eventNames: Record<string, string> = {
  NOTIFICATION_CREATED: 'Создано',
  NOTIFICATION_READ: 'Прочитано',
  NOTIFICATION_RULE_APPLIED: 'Применено правило',
  NOTIFICATION_DELETED: 'Удалено',
}
const historyDateFormat = new Intl.DateTimeFormat('ru-RU', { dateStyle: 'short', timeStyle: 'medium' })
const dateFormat = new Intl.DateTimeFormat('ru-RU', { day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC' })
const numbers = new Intl.NumberFormat('ru-RU')
const longestAverage = computed(() => Math.max(1, ...result.value?.byDay.map(day => day.averageMs ?? 0) ?? []))

function duration(ms: number | null) {
  if (ms === null) return '—'
  if (ms < 1000) return 'меньше 1 с'
  const seconds = Math.round(ms / 1000)
  if (seconds < 60) return `${seconds} с`
  const minutes = Math.round(seconds / 60)
  if (minutes < 60) return `${minutes} мин`
  const hours = Math.floor(minutes / 60)
  return minutes % 60 ? `${hours} ч ${minutes % 60} мин` : `${hours} ч`
}

async function load() {
  const request = ++latestRequest
  loading.value = true
  error.value = ''
  try {
    const response = await api.notifications.getReadAnalytics(days.value)
    if (request === latestRequest) result.value = response
  }
  catch (cause) {
    if (request === latestRequest) error.value = cause instanceof Error ? cause.message : 'Не удалось загрузить статистику'
  }
  finally {
    if (request === latestRequest) loading.value = false
  }
}

function searchRecipient() {
  searchedUsername.value = username.value
  selectedId.value = ''
  recipientNotifications.value = null
  history.value = null
  return loadRecipientNotifications()
}

async function loadRecipientNotifications(before?: string) {
  historyLoading.value = true
  historyError.value = ''
  try {
    const page = await api.notifications.findHistoryByRecipient(searchedUsername.value, before)
    recipientNotifications.value = {
      notifications: [...(recipientNotifications.value?.notifications ?? []), ...page.notifications],
      nextBefore: page.nextBefore,
    }
  }
  catch (cause) {
    historyError.value = cause instanceof Error ? cause.message : 'Не удалось найти уведомления клиента'
  }
  finally {
    historyLoading.value = false
  }
}

async function openHistory(id: string) {
  selectedId.value = id
  history.value = null
  await loadHistory()
  await nextTick()
  historyPanel.value?.scrollIntoView({ block: 'nearest' })
}

async function loadHistory(cursor?: string) {
  historyLoading.value = true
  historyError.value = ''
  try {
    const page = await api.notifications.getHistory(selectedId.value, cursor)
    history.value = {
      events: [...(history.value?.events ?? []), ...page.events],
      nextCursor: page.nextCursor,
    }
  }
  catch (cause) {
    historyError.value = cause instanceof Error ? cause.message : 'Не удалось загрузить историю'
  }
  finally {
    historyLoading.value = false
  }
}

onMounted(load)
watch(days, load)
onBeforeUnmount(() => { latestRequest++ })
</script>

<template>
  <div>
    <PageHeader
      eyebrow=""
      title="Аналитика уведомлений"
      description="Период определяется по дате создания уведомлений в UTC."
    >
      <template #actions>
        <label class="field period">
          <span class="field-label">Период</span>
          <select v-model="days" class="field-input">
            <option v-for="period in periods" :key="period" :value="period">Последние {{ period }} дней</option>
          </select>
        </label>
      </template>
    </PageHeader>

    <StatePanel v-if="loading" kind="loading" title="Загружаем аналитику" />
    <StatePanel v-else-if="error" kind="error" title="Не удалось загрузить аналитику" :description="error">
      <template #actions><button class="btn btn-secondary" type="button" @click="load">Повторить</button></template>
    </StatePanel>
    <StatePanel v-else-if="!result?.summary.totalCount" kind="empty" title="За этот период уведомлений нет" />
    <template v-else>
      <dl class="grid metrics">
        <div class="card">
          <dt>Среднее время до прочтения</dt>
          <dd>{{ duration(result.summary.averageMs) }}</dd>
        </div>
        <div class="card">
          <dt>С записью о прочтении</dt>
          <dd>{{ numbers.format(result.summary.readCount) }}</dd>
        </div>
        <div class="card">
          <dt>Создано за период</dt>
          <dd>{{ numbers.format(result.summary.totalCount) }}</dd>
        </div>
      </dl>

      <section class="card report" aria-labelledby="popular-tags">
        <h3 id="popular-tags" class="card-title">Популярные метки</h3>
        <p v-if="!result.topTags?.length" class="card-text">За этот период уведомлений с метками нет.</p>
        <div v-else class="table-scroll">
          <table>
            <thead>
              <tr><th scope="col">Метка</th><th scope="col">Количество уведомлений</th></tr>
            </thead>
            <tbody>
              <tr v-for="entry in result.topTags" :key="entry.tag">
                <th scope="row">{{ entry.tag }}</th>
                <td>{{ numbers.format(entry.count) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <section class="card report" aria-labelledby="daily-report">
        <h3 id="daily-report" class="card-title">По дням создания</h3>
        <p v-if="result.summary.readCount === 0" class="card-text">За этот период в журнале нет времени прочтения.</p>
        <div class="table-scroll">
          <table>
            <thead>
              <tr><th scope="col">Дата, UTC</th><th scope="col">Создано</th><th scope="col">С записью о прочтении</th><th scope="col">Среднее время</th></tr>
            </thead>
            <tbody>
              <tr v-for="day in result.byDay" :key="day.day">
                <th scope="row">{{ dateFormat.format(new Date(day.day + 'T00:00:00Z')) }}</th>
                <td>{{ numbers.format(day.totalCount) }}</td>
                <td>{{ numbers.format(day.readCount) }}</td>
                <td>
                  <span>{{ duration(day.averageMs) }}</span>
                  <meter v-if="day.averageMs !== null" :value="day.averageMs" :max="longestAverage" aria-hidden="true" />
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>

    <section class="card report history" aria-labelledby="notification-history">
      <h3 id="notification-history" class="card-title">История уведомлений клиента</h3>
      <form class="history-form" @submit.prevent="searchRecipient">
        <label class="field">
          <span class="field-label">Логин клиента</span>
          <input
            v-model.trim="username"
            class="field-input"
            type="text"
            maxlength="40"
            required
            :disabled="historyLoading"
          >
        </label>
        <button class="btn btn-primary" type="submit" :disabled="historyLoading">Найти</button>
      </form>

      <p v-if="historyLoading" class="card-text" role="status">Загружаем данные…</p>
      <p v-if="historyError" class="card-text" role="alert">{{ historyError }}</p>
      <template v-if="recipientNotifications">
        <p v-if="recipientNotifications.notifications.length === 0" class="card-text">
          В журнале нет уведомлений для «{{ searchedUsername }}».
        </p>
        <div v-else class="table-scroll">
          <table>
            <caption>Уведомления клиента «{{ searchedUsername }}»</caption>
            <thead>
              <tr><th scope="col">Уведомление</th><th scope="col">Последнее действие</th><th scope="col">Время</th><th scope="col">История</th></tr>
            </thead>
            <tbody>
              <tr v-for="item in recipientNotifications.notifications" :key="item.notificationId">
                <td>{{ item.title || `Уведомление №${item.notificationId}` }}</td>
                <td>{{ eventNames[item.lastEventType] ?? item.lastEventType }}</td>
                <td>{{ historyDateFormat.format(new Date(item.lastEventAt)) }}</td>
                <td>
                  <button class="btn btn-secondary" type="button" :disabled="historyLoading" @click="openHistory(item.notificationId)">
                    Открыть
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <button
          v-if="recipientNotifications.nextBefore"
          class="btn btn-secondary history-more"
          type="button"
          :disabled="historyLoading"
          @click="loadRecipientNotifications(recipientNotifications.nextBefore)"
        >
          Ещё уведомления
        </button>
      </template>
      <div v-if="history" ref="historyPanel">
        <p v-if="history.events.length === 0" class="card-text">Для уведомления №{{ selectedId }} событий нет.</p>
        <div v-else class="table-scroll">
          <table>
            <caption>История уведомления №{{ selectedId }}</caption>
            <thead>
              <tr><th scope="col">Время</th><th scope="col">Действие</th><th scope="col">Кто выполнил</th><th scope="col">Правило</th></tr>
            </thead>
            <tbody>
              <tr v-for="event in history.events" :key="event.eventId">
                <td>{{ historyDateFormat.format(new Date(event.occurredAt)) }}</td>
                <td>{{ eventNames[event.eventType] ?? event.eventType }}</td>
                <td>{{ event.actorId }}</td>
                <td>{{ event.ruleId ?? '—' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <button
          v-if="history.nextCursor"
          class="btn btn-secondary history-more"
          type="button"
          :disabled="historyLoading"
          @click="loadHistory(history.nextCursor)"
        >
          Ещё события
        </button>
      </div>
    </section>
  </div>
</template>

<style scoped>
.period { min-width: 180px; }
.metrics { margin: 0 0 18px; }
.report + .report { margin-top: 18px; }
.history { margin-top: 18px; }
.history-form { display: flex; flex-wrap: wrap; align-items: end; gap: 12px; }
.history-more { margin-top: 12px; }
caption { padding: 10px 0; text-align: start; }
.metrics dt { color: var(--color-text-secondary); font-size: 14px; }
.metrics dd { margin: 8px 0 0; font-size: clamp(22px, 3vw, 32px); font-weight: 750; }
.table-scroll { overflow-x: auto; }
table { width: 100%; border-collapse: collapse; font-variant-numeric: tabular-nums; }
th,
td { padding: 12px 10px; border-bottom: 1px solid var(--color-border-soft); text-align: start; }
thead th { color: var(--color-text-secondary); font-size: 13px; }
tbody th { white-space: nowrap; font-weight: 600; }
tbody tr:last-child > * { border-bottom: 0; }
meter { display: block; width: min(100%, 190px); height: 8px; margin-top: 4px; }
@media (max-width: 600px) {
  .report { padding: 14px; }
  th,
  td { padding: 8px 5px; }
}
</style>
