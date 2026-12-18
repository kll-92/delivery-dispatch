# 同城即时配送调度与履约平台

基于 **Spring Boot、MySQL、Redis 和 RocketMQ** 的同城配送系统。用户选店下单，商家确认后，平台在 **120 秒** 内分轮匹配附近骑手。骑手接单后，商家开始备货。骑手取货并送达，系统随即释放接单名额。

[调度与履约](#调度与履约) · [并发抢单](#并发抢单) · [本地压测](#本地压测) · [快速启动](#快速启动) · [跑通一笔订单](#跑通一笔订单) · [Docker 发行包](https://github.com/kll-92/delivery-dispatch/releases/tag/v2.0.0)

## 为什么做这个项目

我想通过一笔配送订单，验证后端在并发请求和消息故障下能否守住业务规则。抢单是其中最典型的场景。**多人抢一单，争的是订单归属。同一骑手同时抢多单，争的是剩余名额。** 即使每笔订单都只分配一次，骑手仍可能超额接单。

为此，我分别模拟了 100 名骑手抢同一单、只剩 1 个名额的骑手同时抢 10 单。订单开放后，我还测试了附近运力不足、用户取消与抢单同时发生，以及商家确认消息重复送达时，系统能否正确完成调度。

> 本项目由我独立开发，尚未接入真实商家和骑手。订单、定位、支付和退款均为模拟数据，文中指标来自本地测试。

## 调度与履约

```mermaid
flowchart LR
    A[商家确认] --> B[开放抢单]
    B -->|骑手接单| C[商家备货]
    C --> D[取货并送达]
    B -->|仍在等待| E[扩大范围或重新匹配]
    E -->|提醒新增骑手| B
    B -->|到期无人接单| F[取消并模拟退款]
```

为避免商家备好货后无人配送，平台在骑手接单后才允许商家确认备货完成。用户在骑手接单前可以直接取消订单，接单后需提交取消申请，由管理员审核。

后端使用 Java 21 和 Spring Boot 3.5，通过 Spring Security 管理登录会话和角色权限。Vue 3 工作台按角色展示可操作的订单。骑手在大厅能看到取货门店、距离和配送费，接单后才能查看收件人的电话和详细地址。

## 并发抢单

每名骑手同时最多接 **3 单**。假设骑手已有 2 单在途，又同时抢 A、B 两笔订单。只锁订单时，两个请求操作的是不同行，都可能读到最后一个空位。

系统通过 **Spring 事务和 MySQL 行锁** 先锁骑手，再锁订单。拿到锁后，按数据库时间复核截止时间，并检查定位、距离和剩余名额。只有订单仍开放、尚未分配且未过期，才能绑定骑手。占用名额、绑定订单和记录分配事件一起提交，任一步失败都会回滚。本人重试已接订单时直接返回，避免重复占用名额。

| 本地并发场景 | 验证结果 |
| --- | --- |
| 100 名骑手同时抢一单 | 1 人成功，另 99 人收到冲突响应，订单只占用 1 个名额 |
| 骑手已有 2 单，同时抢 10 笔不同订单 | 开启和关闭限流分别测试，均只新增 1 单，在途总数为 3 |
| 用户取消和骑手抢单同时发生 | 只有一方成功。取消先提交时不产生分配事件，抢单先提交时用户需改走取消申请 |
| 距截止还剩 1 秒，另一事务持锁 2 秒 | 抢单请求拿到锁时已过期，系统拒绝接单，没有残留名额 |

当很多骑手各点一次抢单时，每个人都可能通过账号限流，最终仍会争抢同一行。针对这种热点订单，系统提供可选的 **Redis Lua 预抢**，默认关闭。

第一个请求先取得 2 秒的临时标记。数据库提交成功后，Redis 才短暂记录接单人，其他骑手可以直接收到订单已被接走的提示。如果第一个请求因骑手已满载而失败，系统就释放标记，其他骑手仍有机会接单。如果短暂重试后还没有结果，或 Redis 预抢出现异常，请求会进入 MySQL 事务，由数据库决定归属。

## 门店缓存与接口限流

多个用户可以共用一份门店列表，但从打开页面到点击下单，门店可能已经停用。连续点击和网络重试也可能产生多次下单请求。

| 场景 | 处理方式 | 实际效果 |
| --- | --- | --- |
| 多个用户反复查看同一份门店列表 | Caffeine 在本机缓存 2 秒，Redis 共享缓存随机保留 25–35 秒 | 双实例测试中，一个实例加载列表后，另一个实例首次读取命中 Redis，随后 10 次命中本地缓存 |
| 门店停用后用户仍停留在旧页面 | 变更提交后切换缓存版本，下单时再查 MySQL 确认门店状态 | 用已停用门店的旧信息提交订单，系统拒绝请求，数据库未新增订单 |
| 同一骑手短时间内连续抢不同订单 | Redis Lua 令牌桶按账号和接口限频，同一接口下不同订单共用额度 | 在上述 10 笔并发抢单测试中，5 次请求被限流，其余 5 次中只有 1 次成功 |
| 下单响应丢失，客户端重试 | 同一用户重试时沿用请求号，数据库对用户与请求号的组合设置唯一约束 | 重复请求返回原订单编号，避免重复建单 |

## 异步投递与消费幂等

如果先保存订单再发消息，应用恰好在两步之间退出，就会丢失商家确认事件。平台采用 **事务 Outbox**，把订单状态和待发事件一起写入 MySQL。事务提交后，本地事件可以立即触发匹配，后台再将待发事件投递到 **RocketMQ**。发送失败时逐步延长重试间隔，连续失败 8 次后暂停，管理员可以在排查后重放。后台定时扫描到期任务，补做遗漏的匹配和超时取消。

如果消息已经发出，但发布器没来得及记录成功，恢复后可能重复投递。此时仅检查订单是否仍在等待骑手并不够，因为同一笔订单可能已经进入下一轮匹配。系统在订单锁外筛选骑手，写入结果时再加锁核对订单状态、匹配轮次和截止时间，防止重复提交同一轮匹配结果。

在独立的 RocketMQ 测试中，同一条商家确认消息被消费两次，系统只生成了 **1 轮匹配**，101 名候选骑手各有 1 条提醒记录。订单送达后，骑手占用的名额归零。

## 抢单大厅查询优化

骑手每次翻页，系统都从上一页最后一个订单编号之后继续查找，过滤过期和超出配送范围的订单。在一次订单密集区域的查询中，MySQL 读取了 **4,000 条候选记录**，排序后才返回 50 条。

按订单状态和订单编号建立**联合索引**后，首次压测的查询 P95 只从 36.4 ms 降到 35.5 ms。检查执行计划发现，MySQL 仍然使用旧索引，取出候选记录后还要按订单编号排序。加入可关闭的索引提示后，数据库可以沿联合索引按订单编号依次读取，凑满一页就停止。

在同一游标下，密集区域的样例只读了 **50 条**。把骑手位置改到附近无单的区域后，数据库仍读了 4,000 条才确认没有结果。这个对照说明，能否提前结束扫描还取决于附近有多少符合条件的订单。

## 动态调度与超时处理

固定的小半径会让骑手稀少的区域长时间无人接单，直接通知远处骑手又会增加不必要的提醒。平台通过 **Redis GEO** 估算门店周边运力，结合 MySQL 中的账号状态、定位时效、剩余名额和实际距离复核资格。GEO 不可用时，系统可以直接查库匹配。

首轮在 **1、3、5 公里** 三档中选择能覆盖至少 5 名合格骑手的最小范围。如果 5 公里内仍不足 5 人，就按 5 公里开放。

在本地测试中，1 公里内有 2 人、3 公里内有 7 人，首轮直接开放到 3 公里。按默认策略，30 秒后仍无人接单，范围就扩大到 5 公里。此后每 30 秒重新匹配，直到有人接单或到期。骑手通过 SSE 收到刷新提醒，错过通知也能主动查询大厅，断线重连后页面自动刷新。

抢单期限和后台取消时间分别处理。到达 120 秒就停止接受抢单，后台再将无人接单的订单改为已取消并记录模拟退款。为避免大量订单同时到期时互相阻塞，系统将扩圈和超时扫描分开执行，取消任务逐笔提交，遇到被锁定的订单先跳过，下一轮再处理。

## 本地压测

### 热点订单

使用单个后端实例、MySQL 和 Redis，保留 Outbox 落库，关闭 RocketMQ 投递。每组先预热 1 轮，再测试 4 轮。Python 脚本每轮模拟 100 个骑手账号同时抢一笔新订单，应用计数器记录进入抢单事务的次数。

| 预抢 | 正式请求 | 进入抢单事务 | 成功分配 | 额外分配事件 |
| --- | ---: | ---: | ---: | ---: |
| 关闭 | 400 | 400 | 4 | 0 |
| 开启 | 400 | 4 | 4 | 0 |

开启预抢后，**抢单事务调用次数从 400 次降至 4 次，减少 99%**，初测和复测结果一致。每轮仅 1 名骑手成功，且只占用 1 个名额。每组只有 4 个成功样本，无法据此判断成功请求的延迟是否稳定下降。

### 抢单大厅翻页

关闭消息投递和 Redis 预抢，使用 k6 同时模拟大厅查询和配送履约。每轮持续 60 秒，目标为每秒 400 次查询和 12 笔履约。每笔履约包括接单、备货完成、取货和送达。数据集含 10 万笔历史订单、2,000 笔配送中订单和 5,000 笔待抢订单。

| 查询方案 | 初测 P95 | 复测 P95 | 复测未启动的迭代 |
| --- | ---: | ---: | ---: |
| 原查询 | 36.4 ms | 33.5 ms | 47 |
| 仅增加联合索引 | 35.5 ms | 41.8 ms | 68 |
| 联合索引 + 索引提示 | 2.6 ms | 27.1 ms | 13 |

两次测试的执行计划都显示密集区域样例消除了额外排序，但接口耗时仍有波动。复测中，优化组有 13 次迭代未按计划启动，查询 P99 从基线的 73.4 ms 升至 114.7 ms。后续需要在不同订单密度和持续负载下继续验证尾延迟。

### 订单集中到期

将 350 笔待抢订单的截止时间设为同一时刻，优化前后各测 3 轮。原先每次最多处理 100 笔，最后 50 笔要等到第 4 轮扫描。拆分定时任务、将单次超时处理上限提高至 400 笔并跳过锁冲突后，从到期到数据库记录取消的延迟 P95 由 **4.0–4.4 秒降至 1.1–1.2 秒**。每轮均核对了 350 笔取消记录和对应事件。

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
