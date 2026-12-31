@echo off
chcp 65001 >nul
setlocal enabledelayedexpansion

rem ============================================================
rem  DataAgent 一键启动脚本 (Windows)
rem  功能：检查环境 -> 初始化 MySQL -> 启动后端 -> 启动前端
rem  用法：start.bat           默认启动后端+前端
rem        start.bat backend   只启动后端
rem        start.bat frontend  只启动前端
rem        start.bat init      只初始化数据库
rem ============================================================

set "ROOT=%~dp0"
set "MODE=%~1"
if "%MODE%"=="" set "MODE=all"

echo.
echo ==========================================
echo   DataAgent 启动脚本
echo   模式: %MODE%
echo ==========================================
echo.

rem ---------- 1. 环境检查 ----------
echo [1/4] 检查环境...

where java >nul 2>nul
if errorlevel 1 (
    echo   [错误] 未找到 Java，请安装 JDK 17+ 并配置 JAVA_HOME
    goto :eof
)
for /f "tokens=3" %%v in ('java -version 2^>^&1 ^| findstr /i "version"') do set JV=%%~v
echo   [OK] Java: %JV%

where mvnw >nul 2>nul
where mvn >nul 2>nul
if errorlevel 1 (
    echo   [提示] 未找到 mvn，将使用项目自带 ./mvnw
)

where node >nul 2>nul
if errorlevel 1 (
    echo   [错误] 未找到 Node.js，请安装 Node 18+
    goto :eof
)
for /f "tokens=*" %%v in ('node -v') do set NV=%%v
echo   [OK] Node: %NV%

where pnpm >nul 2>nul
if errorlevel 1 (
    echo   [提示] 未找到 pnpm，前端依赖将用 npm 安装（需 package-lock 或首次生成）
)

echo.

rem ---------- 2. 初始化数据库 ----------
if "%MODE%"=="frontend" goto :skip_db

echo [2/4] 初始化 MySQL 数据库...
echo   数据库连接: 127.0.0.1:3306 / root / root / saa_data_agent
echo.

rem 优先用 Docker 起一个 MySQL（无需本地装 MySQL）
where docker >nul 2>nul
if not errorlevel 1 (
    echo   检测到 Docker，尝试用容器起 MySQL...
    docker ps --filter "name=data-agent-mysql" --format "{{.Names}}" 2>nul | findstr /c:"data-agent-mysql" >nul
    if errorlevel 1 (
        echo   启动 MySQL 容器 (镜像 mysql:8.0)...
        docker run -d --name data-agent-mysql -e MYSQL_ROOT_PASSWORD=root -e MYSQL_DATABASE=saa_data_agent -p 3306:3306 mysql:8.0 2>nul
        if errorlevel 1 (
            echo   [提示] Docker 启动 MySQL 失败(可能端口被占或已有同名容器)，尝试本地 mysql 客户端...
        ) else (
            echo   [OK] MySQL 容器已启动，等待初始化(约20秒)...
            timeout /t 20 /nobreak >nul
        )
    ) else (
        echo   [OK] MySQL 容器已在运行
    )
    echo   注意: 容器方式需手动导入 schema，见下方说明
)

where mysql >nul 2>nul
if errorlevel 1 (
    echo   [警告] 未找到 mysql 命令行客户端，跳过自动导入 schema。
    echo          请任选一种方式初始化表结构：
    echo          A. Docker 容器内导入(推荐)：
    echo             docker exec -i data-agent-mysql mysql -uroot -proot saa_data_agent ^< data-agent-management\src\main\resources\sql\schema.sql
    echo          B. 首次启动后端时自动建表(改 application.yml 的 SQL_INIT=always)
    echo   继续启动后端...
    goto :skip_db
)

rem 尝试用 root/root 导入 schema
mysql -h 127.0.0.1 -u root -proot -e "CREATE DATABASE IF NOT EXISTS saa_data_agent DEFAULT CHARACTER SET utf8mb4;" 2>nul
if errorlevel 1 (
    echo   [提示] root/root 连接失败，尝试交互式导入（会提示输入密码）：
    mysql -h 127.0.0.1 -u root -p -e "CREATE DATABASE IF NOT EXISTS saa_data_agent DEFAULT CHARACTER SET utf8mb4;"
    if errorlevel 1 (
        echo   [错误] 数据库初始化失败，请确认 MySQL 已启动且账号密码正确
        goto :eof
    )
)

mysql -h 127.0.0.1 -u root -proot saa_data_agent < "%ROOT%data-agent-management\src\main\resources\sql\schema.sql" 2>nul
if errorlevel 1 (
    echo   [提示] 无密码导入失败，尝试交互式：
    mysql -h 127.0.0.1 -u root -p saa_data_agent < "%ROOT%data-agent-management\src\main\resources\sql\schema.sql"
)
echo   [OK] 数据库初始化完成
echo.

:skip_db

rem ---------- 3. 启动后端 ----------
if "%MODE%"=="frontend" goto :skip_backend

echo [3/4] 启动后端 (端口 8065)...
echo   首次启动会下载大量依赖，可能需要几分钟
echo.

start "DataAgent-Backend" cmd /k "cd /d "%ROOT%" && mvnw -pl data-agent-management spring-boot:run"

echo   [OK] 后端已在独立窗口启动，等待它打印 Started ... 即可
echo.

:skip_backend

rem ---------- 4. 启动前端 ----------
if "%MODE%"=="backend" goto :end

echo [4/4] 启动前端...
echo   首次需安装依赖（npm install 较慢），之后每次直接启动
echo.

cd /d "%ROOT%data-agent-frontend-nuxt"

if not exist "node_modules" (
    echo   首次运行，安装前端依赖...
    where pnpm >nul 2>nul
    if not errorlevel 1 (
        call pnpm install
    ) else (
        call npm install
    )
)

where pnpm >nul 2>nul
if not errorlevel 1 (
    start "DataAgent-Frontend" cmd /k "cd /d "%ROOT%data-agent-frontend-nuxt" && pnpm dev"
) else (
    start "DataAgent-Frontend" cmd /k "cd /d "%ROOT%data-agent-frontend-nuxt" && npm run dev"
)

echo   [OK] 前端已启动，访问 http://localhost:3000
echo.

:end
echo ==========================================
echo   启动完成！
echo   后端: http://localhost:8065
echo   前端: http://localhost:3000  (通过代理访问后端 /api、/nl2sql)
echo ==========================================
echo.
echo 注意：
echo   1. 若后端启动报数据库连接错误，检查 MySQL 是否已启动、账号密码是否为 root/root
echo   2. 首次启动后端较慢(下载依赖)，请耐心等待
echo   3. 大模型 API Key 通过环境变量 AI_DASHSCOPE_API_KEY 配置(或修改 application.yml)
echo.
pause
