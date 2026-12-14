# 同城即时配送调度与履约平台

面向用户、商家、骑手和平台运营的即时配送系统。商家确认订单后，附近骑手有 **120 秒**可以抢单。平台按运力逐步扩大配送范围，骑手接单后商家才开始备货。

**Java 21 · Spring Boot 3.5 · MySQL · Redis · RocketMQ · Spring Security · Vue 3**

[抢单事务](src/main/java/com/kll/deliverydispatch/grab/GrabService.java) · [附近骑手匹配](src/main/java/com/kll/deliverydispatch/grab/GrabMatcher.java) · [消息可靠投递](src/main/java/com/kll/deliverydispatch/order/mq/DispatchOutboxPublisher.java) · [本地启动](#本地启动)

## 一笔订单如何完成

```mermaid
flowchart LR
    A[用户下单并模拟支付] --> B[商家确认]
    B --> C[开放抢单]
    C -->|骑手接单| D[商家备货]
    D --> E[骑手取货]
    E --> F[送达并释放名额]
    C -->|无人接单| G[扩圈或重新匹配]
    G -->|截止前| C
    C -->|120 秒到期| H[取消并模拟退款]
```

用户在骑手接单前可以直接取消，接单后需要提交取消申请，由管理员审核。调度员可以查看订单与匹配轮次。支付与退款仅模拟状态流转。

## 三个关键设计

### 1. 多人抢一单，同一骑手抢多单

假设骑手已有两笔在途订单，又同时提交两笔不同的抢单请求。只锁订单行时，两次请求操作的是不同记录，都有可能读到剩余一个名额。

[抢单事务](src/main/java/com/kll/deliverydispatch/grab/GrabService.java)先锁骑手行，再锁订单行。等待结束后重新读取数据库时间，校验截止时间、账号、定位和距离。骑手容量条件更新、订单归属和 Outbox 事件在同一事务内提交。

| 并发场景 | 约束 |
| --- | --- |
| 多人同时抢一单 | 只允许处于 OPEN、未绑定骑手且未过期的订单更新为 ASSIGNED |
| 同一骑手同时抢多单 | 在途订单最多 3 笔，订单绑定失败时回滚容量变更 |
| 同一骑手重试已接订单 | 已归属本人时直接返回，避免重复占用名额 |
| 抢单请求在锁等待期间过期 | 即使超时消息尚未送达，也拒绝抢单 |

### 2. 附近运力不足时如何扩圈

[匹配器](src/main/java/com/kll/deliverydispatch/grab/GrabMatcher.java)先用 Redis GEO 估算首轮搜索范围，再由[候选查询](src/main/java/com/kll/deliverydispatch/grab/GrabCandidateReader.java)复核账号、位置有效期、容量与实际距离。GEO 不可用时回退到数据库查询。

- **首轮**从 1 公里开始，合格骑手不足 5 人时立即尝试 3 公里、5 公里。
- **无人接单**时每 30 秒扩大一档，到达 5 公里后继续匹配新上线或刚释放名额的骑手。
- **通知丢失**时，范围内的合格骑手仍可主动抢单。SSE 只发送刷新提示，[骑手大厅](frontend-vue/src/views/GrabView.vue)在重连后重新查询可抢订单。

### 3. 订单已提交，消息发送失败怎么办

业务事务先把待发事件写入 MySQL 的 `dispatch_outbox` 表。[发布器](src/main/java/com/kll/deliverydispatch/order/mq/DispatchOutboxPublisher.java)领取任务后向 RocketMQ 投递，发送失败时退避重试，超过重试上限后由[管理员重放](src/main/java/com/kll/deliverydispatch/order/mq/OutboxAdminController.java)。

发送成功后如果进程在回写状态前退出，同一事件可能再次投递。[匹配轮次写入](src/main/java/com/kll/deliverydispatch/grab/GrabRoundWriter.java)在行锁内复核订单状态和轮次，避免旧消息重复推进。默认由[定时扫描](src/main/java/com/kll/deliverydispatch/grab/GrabRecovery.java)处理到期任务，开启 RocketMQ 定时消息后仍保留扫描补偿。

## 本地性能验证

在 Apple M3 Pro 上同机运行 k6、单个应用实例、MySQL 和 Redis。准备 10 万笔历史订单、2,000 笔配送中订单和 5,000 笔待抢单。每轮持续 60 秒，同时按每秒 400 次大厅查询、12 笔模拟履约发起请求。每笔履约依次调用接单、备货完成、取货和送达接口。

| 大厅查询方案 | 正确返回页数 | 查询 P95 | 漏发任务 |
| --- | ---: | ---: | ---: |
| 原始查询 | 23,966 | 36.40 ms | 34 |
| 仅增加联合索引 | 23,882 | 35.50 ms | 118 |
| 联合索引与查询提示 | 24,000 | 2.57 ms | 0 |
| 高负载后回到原速率 | 24,000 | 2.22 ms | 0 |

只建索引时，实测样例仍选用了旧索引。[大厅查询](src/main/java/com/kll/deliverydispatch/grab/GrabController.java)加入可关闭的索引提示后，MySQL 按 [状态和订单 ID](src/main/resources/sql/11-grab-hall.sql) 顺序读取。在订单密集区，样例从 4,000 条候选进入排序变为读满 50 条即停止。附近无单时仍可能扫描全部候选。

两轮通过的测试各完成 721 笔模拟履约，订单归属、骑手名额和分配事件计数均通过核对。每秒 800 次查询时仍有 58 次任务未能启动。测试使用模拟位置和独立订单，保留 Outbox 落库，关闭消息投递与 Redis 预抢，延长补偿扫描间隔。结果仅反映该环境下的短时读写表现。

## 本地启动

准备 Docker Compose v2。在隔离的本地开发环境中运行以下命令。首次启动前设置独立密码，保留这些变量供后续重启使用。请勿将开发环境端口暴露到公网。

```bash
git clone https://github.com/kll-92/delivery-dispatch.git
cd delivery-dispatch
export MYSQL_ROOT_PASSWORD="$(openssl rand -hex 16)"
export DB_PASSWORD="$(openssl rand -hex 16)"
export BOOTSTRAP_ADMIN_PASSWORD="$(openssl rand -hex 16)"
docker compose up -d --build
docker compose ps
curl -fsS http://localhost:8080/api/v1/ping
```

打开 [登录页](http://localhost:3000/login)。空库首次启动时创建管理员 `admin`，密码为当前终端的 `BOOTSTRAP_ADMIN_PASSWORD`。已有账号不会随环境变量变化而重置。登录后进入 `/grab`。停止服务使用 `docker compose down`，数据卷会保留。

<details>
<summary>在全新本地库中体验一笔订单</summary>

1. 管理员在「创建配送用户」中创建两个专用演示账号 `demo_user` 和 `demo_rider`，分别设置密码。先不要登录骑手账号。
2. 通过商家注册接口创建一家门店。保存本地变量 `SHOP_PASSWORD` 用于登录。

```bash
export SHOP_PASSWORD="$(openssl rand -hex 16)"
curl -fsS http://localhost:8080/api/v1/auth/register/merchant \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"demo_shop\",\"password\":\"$SHOP_PASSWORD\",\"shopName\":\"演示门店\",\"phone\":\"00000000001\",\"address\":\"演示取货点\",\"longitude\":120,\"latitude\":30}"
```

3. 当前骑手档案接口不会自动绑定登录账号。仅在新建的本地演示库执行以下初始化，将专用账号绑定到门店附近的模拟骑手。请勿对已有业务账号执行。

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

4. 使用独立浏览器会话登录用户、商家和骑手。用户下单并支付，商家确认，骑手抢单，商家完成备货，骑手取货并送达。超过定位有效期时可在演示库刷新该骑手的 `last_location_at` 为 `UTC_TIMESTAMP(6)`。页面的「更新定位」会改用浏览器实际坐标。

</details>

### 版本与运行选项

- 新库首次启动会按顺序执行 [SQL 脚本](src/main/resources/sql)。已应用 01–07 的旧库需先备份、在副本验证并停止旧发布器，再依次执行 08–11。已有数据卷不会自动执行新增脚本。
- V2 使用 `grab_order`，与原有 `delivery_order` 分表，共用账号与骑手容量。认证沿用 Spring Security Session 和 CSRF，业务接口位于 `/api/v2`。
- 默认由 MySQL 完成抢单裁决。热点订单可开启 `dispatch.grab.admission` 启用 Redis Lua 预抢。通过 `dispatch.grab.mq-timers` 开启定时消息，通过 `dispatch.grab.hall-index-hint=false` 关闭大厅索引提示。
- 多实例部署可启用 `grab-cluster` 配置，使用 Spring Session Redis 共享会话，并通过 Redis Pub/Sub 转发刷新提示。

### 构建与测试

```bash
# JDK 21 和 Maven 3.9
mvn test

# Node.js 22
cd frontend-vue
npm ci
npm run build
```
