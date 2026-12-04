// ci/_paths.js —— 模块源码目录解析器（唯一真相源）
//
// 【为什么需要它】2026-12-05：仓库目录结构调整（模块从 app/ 移到 app/app/），
// 每个 ci 脚本里都硬写死 'app/src/main/java/...'，改一次目录就要改十几个文件，
// 漏一个就在 CI 深处炸一次（ENOENT）。所以统一在这里解析。
//
// 规则：按顺序试这些候选，取第一个真实存在的：
//   app/app/src   （当前布局：Gradle 根在 app/，模块在 app/app/）
//   app/src       （旧布局：Gradle 根在仓库根，模块在 app/）
// 两边都没有就抛错，不静默返回错路径。

const fs = require('fs');
const path = require('path');

const ROOT = path.join(__dirname, '..');

function findModuleSrc() {
  const cands = ['app/app/src', 'app/src', 'src'];
  for (const c of cands) {
    const p = path.join(ROOT, c);
    try {
      if (fs.statSync(p).isDirectory()) return p;
    } catch (_) {}
  }
  throw new Error('找不到模块 src 目录（已试 app/app/src、app/src、src）');
}

const SRC = findModuleSrc();
const SRC_REL = path.relative(ROOT, SRC).split(path.sep).join('/');

/** 模块内文件绝对路径：src('main/java/com/xundao/yongwuzhijing/Http.kt') */
function src(...parts) { return path.join(SRC, ...parts); }
/** 模块 src 的相对路径（给需要打印/传参的场景） */
function srcRel(...parts) { return path.posix.join(SRC_REL, ...parts); }

module.exports = { ROOT, SRC, SRC_REL, src, srcRel };
