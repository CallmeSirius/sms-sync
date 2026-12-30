const fs = require('fs');
const path = require('path');

const root = __dirname;
const srcPath = path.join(root, 'worker.src.js');
const distPath = path.join(root, 'worker.dist.js');

// 公开版构建：仅把 Worker 源码原样输出为部署产物；
// 个人页面 HTML、收藏数据与头像图片不内嵌，占位常量保持为空。
const worker = fs.readFileSync(srcPath, 'utf8');
fs.writeFileSync(distPath, worker, 'utf8');
console.log('worker.dist.js generated, bytes:', Buffer.byteLength(worker, 'utf8'));
