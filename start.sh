#!/usr/bin/env bash
# ============================================================
#  DataAgent 一键启动脚本 (macOS / Linux / Git Bash)
#  用法：./start.sh            默认启动后端+前端
#        ./start.sh backend    只启动后端
#        ./start.sh frontend   只启动前端
#        ./start.sh init       只初始化数据库
# ============================================================

set -e
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODE="${1:-all}"

echo ""
echo "=========================================="
echo "  DataAgent 启动脚本  模式: $MODE"
echo "=========================================="
echo ""

# ---------- 1. 环境检查 ----------
echo "[1/4] 检查环境..."

if ! command -v java >/dev/null 2>&1; then
  echo "  [错误] 未找到 Java，请安装 JDK 17+"
  exit 1
fi
echo "  [OK] Java: $(java -version 2>&1 | head -1)"

if ! command -v node >/dev/null 2>&1; then
  echo "  [错误] 未找到 Node.js，请安装 Node 18+"
  exit 1
fi
echo "  [OK] Node: $(node -v)"

if command -v pnpm >/dev/null 2>&1; then
  PM=pnpm
else
  PM=npm
  echo "  [提示] 未找到 pnpm，前端用 npm 代替"
fi
echo ""

# ---------- 2. 初始化数据库 ----------
if [ "$MODE" != "frontend" ]; then
  echo "[2/4] 初始化 MySQL 数据库 (root/root @ 127.0.0.1:3306 / saa_data_agent)..."

  # 优先用 Docker 起 MySQL（无需本地装 MySQL）
  if command -v docker >/dev/null 2>&1; then
    if ! docker ps --filter "name=data-agent-mysql" --format "{{.Names}}" 2>/dev/null | grep -q "data-agent-mysql"; then
      echo "  启动 MySQL 容器 (mysql:8.0)..."
      docker run -d --name data-agent-mysql \
        -e MYSQL_ROOT_PASSWORD=root -e MYSQL_DATABASE=saa_data_agent \
        -p 3306:3306 mysql:8.0 2>/dev/null || echo "  [提示] Docker 启动 MySQL 失败，尝试本地 mysql"
      sleep 15
    else
      echo "  [OK] MySQL 容器已在运行"
    fi
  fi

  if command -v mysql >/dev/null 2>&1; then
    mysql -h 127.0.0.1 -u root -proot -e "CREATE DATABASE IF NOT EXISTS saa_data_agent DEFAULT CHARACTER SET utf8mb4;" 2>/dev/null \
      || mysql -h 127.0.0.1 -u root -p -e "CREATE DATABASE IF NOT EXISTS saa_data_agent DEFAULT CHARACTER SET utf8mb4;"
    mysql -h 127.0.0.1 -u root -proot saa_data_agent < "$ROOT/data-agent-management/src/main/resources/sql/schema.sql" 2>/dev/null \
      || mysql -h 127.0.0.1 -u root -p saa_data_agent < "$ROOT/data-agent-management/src/main/resources/sql/schema.sql"
    echo "  [OK] schema 导入完成"
  else
    echo "  [警告] 未找到 mysql 客户端，请任选一种方式导入 schema："
    echo "         A. Docker 容器内导入: docker exec -i data-agent-mysql mysql -uroot -proot saa_data_agent < data-agent-management/src/main/resources/sql/schema.sql"
    echo "         B. 首次启动后端自动建表(改 application.yml 的 SQL_INIT=always)"
  fi
  echo ""
fi

# ---------- 3. 启动后端 ----------
if [ "$MODE" != "frontend" ]; then
  echo "[3/4] 启动后端 (端口 8065)，日志见 backend.log..."
  (cd "$ROOT" && ./mvnw -pl data-agent-management spring-boot:run > "$ROOT/backend.log" 2>&1 &)
  echo "  [OK] 后端已后台启动，日志: $ROOT/backend.log"
  echo ""
fi

# ---------- 4. 启动前端 ----------
if [ "$MODE" != "backend" ]; then
  echo "[4/4] 启动前端..."
  cd "$ROOT/data-agent-frontend-nuxt"
  if [ ! -d node_modules ]; then
    echo "  首次运行，安装前端依赖..."
    $PM install
  fi
  echo "  [OK] 前端已启动，访问 http://localhost:3000"
  echo ""
  $PM run dev
fi

echo "=========================================="
echo "  后端: http://localhost:8065"
echo "  前端: http://localhost:3000"
echo "=========================================="
