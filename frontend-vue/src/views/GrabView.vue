<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { session } from '../router'
import http from '../api/http'

type Row = {
  id: number
  shop: string
  pickup: string
  recipient: string
  phone: string
  address: string
  state: string
  payment: string
  decision?: string
  reason?: string
  radius_km: number
  remaining: number
  turn: number
  rider_id: number
  fee: number
  meters: number
}
const role = session.role
const rider = role === 'RIDER',
  customer = role === 'CUSTOMER',
  ops = role === 'ADMIN' || role === 'DISPATCHER'
const title = {
  CUSTOMER: '我的配送',
  RIDER: '骑手工作台',
  MERCHANT: '门店履约',
  ADMIN: '平台订单',
  DISPATCHER: '调度监控',
}[role || 'CUSTOMER']
const labels: Record<string, string> = {
  UNPAID: '待支付',
  PAID: '待商家确认',
  OPEN: '等待骑手',
  ASSIGNED: '骑手已接单 · 备货中',
  READY: '等待取货',
  DELIVERING: '配送中',
  DONE: '已送达',
  CANCELLED: '已取消',
}
const review: Record<string, string> = {
  PENDING: '取消审核中',
  DENIED: '取消未通过',
  APPROVED: '已批准取消',
  CLOSED: '审核已结束',
}
const orders = ref<Row[]>([]),
  hall = ref<Row[]>([]),
  shops = ref<{ id: number; name: string; address: string }[]>([])
const stats = ref<{ state: string; total: number }[]>([])
const position = ref('请更新定位'),
  live = ref(false),
  busy = ref(false),
  tick = ref(0)
const form = reactive({
  merchantId: null as number | null,
  recipient: '',
  phone: '',
  address: '',
  requestKey: crypto.randomUUID(),
})
const account = reactive({ username: '', password: '', role: 'CUSTOMER' })
const options = { baseURL: '/api/v2' }
const get = async (path: string) => (await http.get(path, options)).data
const pages = ref<number[]>([]),
  areas = ref<number[]>([])
const before = computed(() => pages.value.at(-1)),
  after = computed(() => areas.value.at(-1))
let sequence = 0,
  stream: EventSource,
  timer: number,
  delay: number,
  origin = Date.now()
async function refresh() {
  const seq = ++sequence
  const [rows, near, profile, summary] = await Promise.all([
    get('/orders' + (before.value ? '?before=' + before.value : '')),
    rider ? get('/rider/hall?after=' + (after.value || 0)) : [],
    rider ? get('/rider/status') : null,
    ops ? get('/ops/summary') : [],
  ])
  if (seq !== sequence) return
  orders.value = rows
  hall.value = near
  stats.value = summary
  if (profile) {
    const r = profile
    position.value =
      '在途 ' +
      r.count +
      '/3 · ' +
      (!r.enabled ? '已停用' : r.count >= 3 ? '名额已满' : r.fresh ? '定位有效' : '定位已失效，请更新')
  }
  origin = Date.now()
  tick.value = 0
}
function changePage(stack: number[], cursor?: number) {
  if (cursor === undefined) stack.pop()
  else stack.push(cursor)
  return refresh()
}
function schedule() {
  clearTimeout(delay)
  delay = window.setTimeout(refresh, 200)
}
function seconds(row: Row) {
  return Math.max(0, row.remaining - tick.value)
}
onMounted(async () => {
  if (customer) shops.value = await get('/customer/shops')
  stream = new EventSource('/api/v2/events')
  stream.onopen = () => {
    live.value = true
    areas.value = []
    schedule()
  }
  stream.onerror = () => {
    live.value = false
  }
  stream.onmessage = (e) => {
    if (e.data === 'refresh') schedule()
  }
  timer = window.setInterval(() => {
    tick.value = Math.floor((Date.now() - origin) / 1000)
    if (tick.value >= 10) schedule()
  }, 1000)
  await refresh()
})
onUnmounted(() => {
  stream?.close()
  clearInterval(timer)
  clearTimeout(delay)
})
async function write(fn: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  try {
    await fn()
  } catch {
    /* http 已提示原因 */
  } finally {
    busy.value = false
    await refresh()
  }
}
function submit() {
  write(async () => {
    await http.post('/customer/orders', form, options)
    form.requestKey = crypto.randomUUID()
    pages.value = []
    ElMessage.success('已下单，请在订单中模拟支付')
  })
}
function addCustomer() {
  write(async () => {
    await http.post('/accounts', account)
    account.username = ''
    account.password = ''
    ElMessage.success('已创建用户账号')
  })
}
function locate() {
  if (!navigator.geolocation) return ElMessage.warning('请在 HTTPS 或 localhost 下使用定位')
  navigator.geolocation.getCurrentPosition(
    ({ coords }) =>
      write(async () => {
        await http.post('/rider/me/location', {
          longitude: +coords.longitude.toFixed(7),
          latitude: +coords.latitude.toFixed(7),
        })
        areas.value = []
      }),
    () => ElMessage.warning('未获得定位权限，请在浏览器中允许定位'),
    { timeout: 10000 },
  )
}
async function act(row: Row, key: string) {
  if (['approve', 'cancel', 'reject', 'deny', 'request'].includes(key)) {
    try {
      await ElMessageBox.confirm(
        '请确认操作订单 #' + row.id + (row.state === 'DELIVERING' ? '，已取货，请先人工核实。' : ''),
        '订单处理',
      )
    } catch {
      return
    }
  }
  write(async () => {
    await http.patch('/' + role.toLowerCase() + '/orders/' + row.id + '/' + key, null, options)
    if (key === 'accept') {
      pages.value = []
      ElMessage.success('抢单成功，请等待商家备好')
    }
  })
}
function actions(o: Row) {
  const s = o.state
  const result: Record<string, string> = {}
  if (customer) {
    if (s === 'UNPAID') result.pay = '模拟支付'
    if (['UNPAID', 'PAID', 'OPEN'].includes(s)) result.cancel = '取消订单'
    if (['ASSIGNED', 'READY', 'DELIVERING'].includes(s) && !o.decision) result.request = '申请取消'
  }
  if (role === 'MERCHANT') {
    if (s === 'PAID') return { confirm: '确认并开放抢单', reject: '拒单' }
    if (s === 'ASSIGNED') result.ready = '备货完成'
  }
  if (rider) {
    if (s === 'READY') result.pickup = '确认取货'
    if (s === 'DELIVERING') result.complete = '确认送达'
  }
  if (role === 'ADMIN' && o.decision === 'PENDING') return { approve: '批准取消', deny: '驳回' }
  return result
}
async function history(id: number) {
  const rows: { turn: number; radius_km: number; eligible: number }[] = await get('/ops/rounds/' + id)
  ElMessageBox.alert(
    rows
      .map((r) => '第 ' + r.turn + ' 轮 · ' + r.radius_km + ' 公里内 ' + r.eligible + ' 人')
      .join(' / ') || '尚未匹配',
    '调度记录 #' + id,
  )
}
async function logout() {
  await http.post('/auth/logout')
  location.assign('/login')
}
</script>

<template>
  <main>
    <header>
      <b>同城配送</b><span :class="{ ok: live }">{{ live ? '实时连接' : '重连中' }}</span>
      <small>{{ session.username }}</small
      ><button class="plain" @click="logout">退出</button>
    </header>
    <section class="bar">
      <h1>{{ title }}</h1>
      <button class="plain" @click="refresh">刷新</button>
    </section>
    <form v-if="customer" @submit.prevent="submit">
      <h2>新建配送单</h2>
      <select v-model="form.merchantId" required>
        <option :value="null" disabled>选择取货门店</option>
        <option v-for="s in shops" :key="s.id" :value="s.id">{{ s.name }} · {{ s.address }}</option>
      </select>
      <input v-model.trim="form.recipient" placeholder="收件人" maxlength="64" required />
      <input v-model.trim="form.phone" placeholder="联系电话" type="tel" maxlength="20" required />
      <input v-model.trim="form.address" placeholder="详细收货地址" maxlength="255" required />
      <button :disabled="busy">提交订单 · ¥6</button>
    </form>
    <details v-if="role === 'ADMIN'">
      <summary>创建配送用户</summary>
      <form @submit.prevent="addCustomer">
        <input v-model.trim="account.username" required placeholder="新用户名" />
        <input
          v-model="account.password"
          type="password"
          minlength="8"
          autocomplete="new-password"
          required
          placeholder="至少 8 位密码"
        />
        <button :disabled="busy">创建账号</button>
      </form>
    </details>
    <section v-if="ops" class="stats">
      <span v-for="s in stats" :key="s.state"
        >{{ labels[s.state] }} <b>{{ s.total }}</b></span
      >
    </section>
    <section v-if="rider">
      <div class="bar">
        <strong>{{ position }}</strong
        ><button @click="locate">更新定位</button>
      </div>
      <h2>附近可抢</h2>
      <p v-if="!hall.length">暂无可抢订单，请确认定位有效且仍有接单名额。</p>
      <div class="grid">
        <article v-for="o in hall" :key="o.id">
          <div class="bar">
            <b>{{ o.shop }}</b
            ><em>¥{{ o.fee }}</em>
          </div>
          <p>#{{ o.id }} · 距取货点 {{ Math.round(o.meters) }} 米</p>
          <button :disabled="busy || !seconds(o)" @click="act(o, 'accept')">
            抢单 · {{ seconds(o) }} 秒
          </button>
        </article>
      </div>
      <button
        v-if="after"
        class="plain"
        @click="changePage(areas)"
      >
        上一页
      </button>
      <button
        v-if="hall.length === 50"
        class="plain"
        @click="changePage(areas, hall[49].id)"
      >
        下一页
      </button>
    </section>
    <h2>{{ rider ? '我的履约' : '订单记录' }}</h2>
    <p v-if="!orders.length">暂无订单</p>
    <div class="grid">
      <article v-for="o in orders" :key="o.id">
        <div class="bar">
          <b>#{{ o.id }} · {{ o.shop }}</b
          ><span>{{ labels[o.state] }}</span>
        </div>
        <p>{{ o.pickup }} → {{ o.address }}</p>
        <p>
          {{ o.recipient }} · {{ o.phone }} · ¥{{ o.fee }}
          {{ o.payment === 'REFUNDED' ? '已模拟退款' : '' }}
        </p>
        <p v-if="o.state === 'OPEN'">范围 {{ o.radius_km }} 公里 · 剩余 {{ seconds(o) }} 秒</p>
        <p v-if="o.reason || o.decision">{{ o.reason }} {{ review[o.decision || ''] }}</p>
        <button
          v-for="(label, key) in actions(o)"
          :key="key"
          :disabled="busy"
          @click="act(o, String(key))"
        >
          {{ label }}
        </button>
        <button v-if="ops" class="plain" @click="history(o.id)">调度记录</button>
      </article>
    </div>
    <button
      v-if="before"
      class="plain"
      @click="changePage(pages)"
    >
      上一页
    </button>
    <button
      v-if="orders.length === 50"
      class="plain"
      @click="changePage(pages, orders[49].id)"
    >
      下一页
    </button>
  </main>
</template>

<style scoped>
main {
  max-width: 1080px;
  margin: auto;
  padding: 0 5% 64px;
  color: #142b38;
}
header,
.bar,
.stats {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
header {
  border-bottom: 1px solid #dbe4e9;
  padding: 18px 0;
}
header b {
  font-size: 18px;
  letter-spacing: 2px;
  margin-right: auto;
}
.bar {
  justify-content: space-between;
}
h1 {
  font-size: 28px;
  margin: 30px 0;
}
h2 {
  font-size: 18px;
  margin: 26px 0 14px;
}
.grid,
form {
  display: grid;
  gap: 14px;
  grid-template-columns: repeat(auto-fit, minmax(min(290px, 100%), 1fr));
}
article,
form,
details {
  background: white;
  border: 1px solid #e1e9ed;
  border-radius: 14px;
  padding: 20px;
  overflow-wrap: anywhere;
}
form h2,
select {
  grid-column: 1/-1;
  margin: 0;
}
input,
select,
button {
  font: inherit;
  font-size: 14px;
  border-radius: 8px;
  padding: 11px 14px;
  min-width: 0;
  border: 1px solid #cedbe2;
  background: white;
  color: inherit;
}
button,
summary {
  cursor: pointer;
}
button {
  background: #006c60;
  color: white;
  border: none;
  margin: 4px 6px 4px 0;
}
button:disabled {
  opacity: 0.5;
  cursor: default;
}
button.plain,
span {
  background: #e7eef4;
  color: #385168;
}
span {
  font-size: 13px;
  padding: 6px 10px;
  border-radius: 8px;
}
span.ok,
article span {
  background: #def6ef;
  color: #056453;
}
em {
  font-style: normal;
  font-size: 21px;
  color: #006c60;
  font-weight: 700;
}
p {
  font-size: 14px;
  color: #506577;
  line-height: 1.6;
}
.stats {
  margin: 16px 0;
}
</style>
