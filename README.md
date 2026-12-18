# 同城即时配送调度与履约平台

基于 **Spring Boot、MySQL、Redis 和 RocketMQ** 的同城配送系统。用户选择取货门店下单，商家确认后，平台在 **120 秒** 内分轮匹配附近骑手。骑手接单后商家开始备货，送达后系统释放骑手名额。支付和退款均为模拟操作。

[并发抢单](#并发抢单) · [调度与履约](#调度与履约) · [本地压测](#本地压测) · [快速启动](#快速启动) · [跑通一笔订单](#跑通一笔订单) · [Docker 发行包](https://github.com/kll-92/delivery-dispatch/releases/tag/v2.0.0)

> **同一订单只能分配一次，同一骑手最多同时接 3 单。**
>
> 本地对照测试中，每轮 100 名骑手争抢一笔新订单。开启 Redis 预抢后，4 轮累计进入 MySQL 抢单事务的请求从 **400 次降至 4 次**，每轮仍只有一人接单成功。

## 并发抢单

一名骑手已有两单在途，又同时提交了 A、B 两笔抢单请求。两个请求锁住的是不同订单，仅靠订单行锁，无法阻止它们同时占用最后一个名额。

[GrabService.accept](src/main/java/com/kll/deliverydispatch/grab/GrabService.java) 用 Spring 事务和 MySQL 行锁处理两种竞争。

1. **同一骑手抢多单。** 先锁骑手行，再锁订单行。如果订单已归属本人，重试时直接返回。新请求在锁等待结束后读取数据库时间，复核截止时间、定位、距离和剩余名额。
2. **多人抢同一单。** 先占用一个骑手名额，再按下面的条件绑定订单。若更新行数为零，事务回滚并释放名额。成功时，订单、名额和 Outbox 事件一起提交。

```sql
UPDATE grab_order SET rider_id = ?, state = 'ASSIGNED', next_at = NULL
WHERE id = ? AND state = 'OPEN' AND rider_id IS NULL AND deadline > UTC_TIMESTAMP(6)
```

即使超时任务尚未执行，排队等锁期间错过截止时间的请求也无法接单。

**热点订单可开启 [Redis Lua 预抢](src/main/java/com/kll/deliverydispatch/grab/GrabAdmission.java)，默认关闭。** 第一个请求取得 [2 秒临时标记](src/main/resources/lua/grab_enter.lua)，数据库提交后才[记录成功骑手](src/main/resources/lua/grab_finish.lua)。只有确认其他骑手已接单才提前返回冲突。如果第一个请求仍在处理中，后续请求会短暂重试。重试耗尽或预抢访问 Redis 失败时，请求回到 MySQL 事务。

## 调度与履约

后端采用 Java 21 和 Spring Boot 3.5，通过 Spring Security 管理会话和角色权限。Vue 3 工作台通过 SSE 接收刷新提示，登录后的写请求携带 CSRF 令牌。

```mermaid
flowchart LR
    A[商家确认] --> B[开放抢单]
    B -->|骑手接单| C[商家备货]
    C --> D[取货并送达]
    B -->|仍在等待| E[扩大范围或重新匹配]
    E -->|提醒新增骑手| B
    B -->|到期无人接单| F[取消并模拟退款]
```

### 按附近运力选择匹配半径

[匹配器](src/main/java/com/kll/deliverydispatch/grab/GrabMatcher.java) 用 Redis GEO 估算首轮查询范围，再由[候选查询](src/main/java/com/kll/deliverydispatch/grab/GrabCandidateReader.java)复核账号、定位时效、容量和实际距离。首轮从 **1、3、5 公里** 中选能覆盖至少 5 名合格骑手的最小半径。5 公里内仍不足 5 人时，按 5 公里开放。

例如，1 公里内有 2 人，3 公里内有 8 人，首轮直接选 3 公里。30 秒后仍无人接单，范围扩大到 5 公里，此后每 30 秒重新匹配。骑手即使错过通知，也能从[抢单大厅](frontend-vue/src/views/GrabView.vue)主动接单。

### 可靠投递与消费幂等

商家确认时，系统在同一事务中把订单更新为 `OPEN`，并将事件写入 `dispatch_outbox`。提交后，[本地事件](src/main/java/com/kll/deliverydispatch/grab/GrabEvents.java)触发首轮匹配，后台[发布器](src/main/java/com/kll/deliverydispatch/order/mq/DispatchOutboxPublisher.java)另行投递到 RocketMQ。发送失败时退避重试，连续失败 8 次后暂停，支持[管理员重放](src/main/java/com/kll/deliverydispatch/order/mq/OutboxAdminController.java)。

本地事件与 [RocketMQ 消费者](src/main/java/com/kll/deliverydispatch/order/mq/DispatchRocketMqConsumer.java)可能同时触发匹配。系统先在订单锁外筛选候选骑手，[写入匹配结果](src/main/java/com/kll/deliverydispatch/grab/GrabRoundWriter.java)时再加锁核对状态、轮次和截止时间。一旦某个请求推进了轮次，另一个请求就不能再用旧快照写入。[定时扫描](src/main/java/com/kll/deliverydispatch/grab/GrabRecovery.java)补做遗漏的匹配，并取消到期无人接单的订单。

<details>
<summary>门店缓存、接口限流与下单幂等</summary>

| 场景 | 处理方式 |
| --- | --- |
| 用户频繁查看门店 | [门店列表](src/main/java/com/kll/deliverydispatch/merchant/service/ShopDirectory.java)先查 Caffeine（2 秒），再查 Redis（25–35 秒）。门店变更提交后切换缓存版本，避免旧查询覆盖新数据。下单时再查库确认门店可用。 |
| 同一骑手连续抢不同订单 | [令牌桶](src/main/java/com/kll/deliverydispatch/common/ratelimit/RateLimitService.java)按账号、HTTP 方法和路径模板限频，订单 ID 改变时仍共用一个桶。[Lua 脚本](src/main/resources/lua/token_bucket.lua)原子更新令牌。 |
| 客户端没收到下单响应 | 重试时沿用请求号。数据库通过 [`UNIQUE(customer_id, request_key)`](src/main/resources/sql/08-grab.sql) 防止重复建单，服务返回已有订单 ID。 |

</details>

## 本地压测

两组实验均使用单个后端实例、MySQL 和 Redis，保留 Outbox 落库，关闭 RocketMQ 投递。以下为历史本地实测，未计入消息送达耗时。

### 热点订单

Python 通过线程屏障让 100 名不同骑手同时请求同一笔新订单。每组预热 1 轮，正式 4 轮，按 [预抢入口计数器](src/main/java/com/kll/deliverydispatch/grab/GrabAdmission.java) 统计实际调用抢单事务的次数。

| 预抢 | 正式请求 | 进入抢单事务 | 成功分配 | 额外分配事件 |
| --- | ---: | ---: | ---: | ---: |
| 关闭 | 400 | 400 | 4 | 0 |
| 开启 | 400 | 4 | 4 | 0 |

初测与复测均观察到事务调用减少 **99%**。复测逐轮核对了订单归属、骑手名额和分配事件，每轮只占用 1 个名额。这项优化减少了进入数据库争抢行锁的请求，吞吐量与成功请求的延迟需要单独测量。

### 抢单大厅翻页

[大厅接口](src/main/java/com/kll/deliverydispatch/grab/GrabController.java)按 `id > ?` 游标翻页，过滤过期及超出距离的订单，按 ID 升序返回最多 50 条。只加 [`(state, id)` 联合索引](src/main/resources/sql/11-grab-hall.sql) 后，MySQL 仍可能选择旧索引。在密集区域选取同一游标对比，原查询读取 4,000 条候选后排序，启用索引提示后沿索引读取 50 条就能返回。附近无单时，仍可能扫描整个候选区间。

k6 每轮运行 60 秒，目标为每秒 400 次大厅查询和 12 笔模拟履约（接单、备货完成、取货、送达）。数据集含 10 万笔历史订单、2,000 笔配送中订单和 5,000 笔待抢订单。

| 大厅查询 | 初测 P95 | 复测 P95 | 复测未启动的迭代 |
| --- | ---: | ---: | ---: |
| 原查询 | 36.4 ms | 33.5 ms | 47 |
| 仅增加联合索引 | 35.5 ms | 41.8 ms | 68 |
| 联合索引 + 索引提示 | 2.6 ms | 27.1 ms | 13 |

两次测试都消除了该样例的额外排序，但端到端耗时波动较大。复测中优化组仍有 13 次迭代未按计划启动，查询 P99 由基线的 73.4 ms 升至 114.7 ms。持续负载下的尾延迟仍需优化。

## 快速启动

使用 Docker Compose v2 和 OpenSSL，在全新的本地开发环境执行。已有同名容器或数据卷时，请先隔离环境。首次构建需要联网拉取依赖，Compose 会启动前后端、MySQL 8.4、Redis 7.4 和 RocketMQ 5.3.2。

```bash
git clone https://github.com/kll-92/delivery-dispatch.git
cd delivery-dispatch

# 首次启动生成独立密码，重启时保留 .env
umask 077
if [ ! -e .env ]; then
  for key in MYSQL_ROOT_PASSWORD DB_PASSWORD BOOTSTRAP_ADMIN_PASSWORD; do
    echo "$key=$(openssl rand -hex 24)"
  done > .env
fi

docker compose config --quiet
docker compose up -d --build
docker compose ps
```

打开 [登录页](http://localhost:3000/login) · [接口文档](http://localhost:8080/swagger-ui.html) · [连通性检查](http://localhost:3000/api/v1/ping)

空库首次启动时创建管理员 `admin`，密码见本地 `.env` 的 `BOOTSTRAP_ADMIN_PASSWORD`，请勿共享该文件。已有账号不会随环境变量重置。启动慢时用 `docker compose logs -f app` 查看进度。停止服务用 `docker compose down`，数据卷会保留。

<details>
<summary>使用预构建的 Linux amd64 发行包</summary>

从 [v2.0.0](https://github.com/kll-92/delivery-dispatch/releases/tag/v2.0.0) 下载 `delivery-dispatch-linux-amd64.tar.gz` 和 `SHA256SUMS` 到同一空目录。发行包包含前后端镜像，首次仍需拉取中间件。ARM 主机运行此包需支持 amd64 模拟。

```bash
shasum -a 256 -c SHA256SUMS  # Linux 也可使用 sha256sum -c SHA256SUMS
# 校验通过后继续
mkdir delivery-v2
tar -xzf delivery-dispatch-linux-amd64.tar.gz -C delivery-v2
cd delivery-v2
docker load -i images.tar
# ARM 主机启用模拟后执行 export DOCKER_DEFAULT_PLATFORM=linux/amd64
```

在解压目录执行上方从 `umask 077` 到 `fi` 的密码生成步骤，随后运行 `docker compose up -d --no-build`。[发行构建记录](https://github.com/kll-92/delivery-dispatch/actions/runs/49191854183)验证了前端入口、API 连通性、CSRF 接口、数据库索引和 Broker 注册。

</details>

## 跑通一笔订单

在空库中先体验无人接单，无需创建骑手或手动修改数据库。

管理员在「创建配送用户」中创建 `demo_user`。执行以下命令注册门店，商家账号为 `demo_shop`，密码使用你在终端输入的值。

```bash
# 在 Bash 中输入 8 至 72 位字母或数字作为本地演示密码
printf '演示门店密码 '
read -rs SHOP_PASSWORD
echo
curl -fsS http://localhost:8080/api/v1/auth/register/merchant \
  -H 'Content-Type: application/json' \
  -d @- <<JSON
{
  "username": "demo_shop", "password": "$SHOP_PASSWORD",
  "shopName": "演示门店", "phone": "00000000001",
  "address": "演示取货点", "longitude": 120, "latitude": 30
}
JSON
unset SHOP_PASSWORD
```

使用独立的浏览器会话分别登录三个账号。

| 角色 | 操作与预期结果 |
| --- | --- |
| 用户 | 选择「演示门店」，填写模拟收件信息，提交订单并点击「模拟支付」。 |
| 商家 | 在「门店履约」中点击「确认并开放抢单」，订单进入「等待骑手」。 |
| 管理员 | 打开「调度记录」。没有骑手时，首轮直接选 5 公里，约每 30 秒重新匹配。120 秒到期后，等后台扫描完成，订单应显示「已取消」和「已模拟退款」。 |

<details>
<summary>加入模拟骑手，验证抢单、备货、取货和送达</summary>

管理员通过「创建配送用户」再建一个专用账号 `demo_rider`，暂不登录。当前页面不自动绑定骑手档案。仅在上述全新本地演示库执行一次以下 SQL，将模拟位置设在门店。

```bash
docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<'SQL'
START TRANSACTION;
INSERT INTO rider (account_id, rider_no, name, phone, status, longitude, latitude, last_location_at)
SELECT id, 'DEMO-R01', '演示骑手', '00000000002', 1, 120, 30, UTC_TIMESTAMP(6)
FROM app_account WHERE username='demo_rider' AND role='CUSTOMER';
UPDATE app_account a JOIN rider r ON r.account_id=a.id
SET a.role='RIDER' WHERE a.username='demo_rider' AND r.rider_no='DEMO-R01';
COMMIT;
SQL
```

用户再次下单并模拟支付。商家确认后，骑手在大厅抢单，商家点击「备货完成」，骑手先后点击「确认取货」「确认送达」。送达后检查在途名额是否释放。接单前用户可以直接取消，接单后需申请并由管理员审核。

模拟定位默认有效 300 秒。过期后可在演示库将该骑手的 `last_location_at` 更新为 `UTC_TIMESTAMP(6)`。页面「更新定位」使用浏览器实际坐标，可能离开演示门店的配送范围。

</details>

## 开发与测试

```bash
# 在仓库根目录，使用 JDK 21、Maven 3.9 和 Node.js 22
mvn test
(cd frontend-vue && npm ci && npm run build)
```

[后端测试](src/test/java/com/kll/deliverydispatch) · [数据表与索引](src/main/resources/sql) · [应用配置](src/main/resources/application.yml) · [容器编排](docker-compose.yml)

<details>
<summary>本机开发、版本兼容与运行开关</summary>

在仓库根目录连接本地 MySQL 8.4 和 Redis 7.4。以下示例使用 Bash，假设已创建独立空库 `delivery_dispatch` 并授予 `delivery_user` 建表权限。只对空库执行一次初始化脚本。

```bash
export DB_USERNAME=delivery_user
export DB_URL='jdbc:mysql://127.0.0.1:3306/delivery_dispatch?serverTimezone=UTC'
export REDIS_HOST=127.0.0.1 REDIS_PORT=6379
read -rs -p '数据库密码: ' DB_PASSWORD
echo
read -rs -p '管理员初始密码: ' BOOTSTRAP_ADMIN_PASSWORD
echo
export DB_PASSWORD BOOTSTRAP_ADMIN_PASSWORD
cat src/main/resources/sql/*.sql | mysql -h 127.0.0.1 -u "$DB_USERNAME" -p delivery_dispatch
mvn -DskipTests package
DISPATCH_MESSAGING_ENABLED=false java -jar target/delivery-dispatch-*.jar
```

另开终端，在 `frontend-vue` 执行 `npm ci && npm run dev`，访问 [开发登录页](http://localhost:5173/login)。此模式关闭 RocketMQ 投递，保留 Outbox 落库和定时扫描。要联调消息链路，设置 `ROCKETMQ_NAME_SERVER` 并将 `DISPATCH_MESSAGING_ENABLED` 改为 `true`。

- V2 接口在 `/api/v2`，订单表为 `grab_order`，与旧版 `delivery_order` 分开，账号与骑手容量共用。已应用 01–07 的旧库需先备份、在副本验证并停止旧发布器，再依次执行 08–11。已有数据卷不会自动执行新增脚本。
- `dispatch.grab.admission=true` 开启 Redis 预抢。`dispatch.grab.hall-index-hint=false` 关闭大厅索引提示。
- `dispatch.grab.mq-timers=true` 启用扩圈和超时定时消息，同时保留扫描补偿。
- `grab-cluster` 配置使用 Spring Session Redis 共享会话，通过 Redis Pub/Sub 跨节点转发刷新提示。

</details>
