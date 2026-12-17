// 자료 백업·복원 도구
//   node server/backup.js export 파일.json            내장 저장소(storage/store.json) → 파일
//   node server/backup.js export 파일.json --upstash  Vercel 의 Upstash → 파일 (UPSTASH_URL, UPSTASH_TOKEN 필요)
//   node server/backup.js import 파일.json            파일 → 내장 저장소 (서버를 멈춘 뒤 실행)
//   node server/backup.js export 파일.json --redis    Redis(REDIS_URL) → 파일
//   node server/backup.js import 파일.json --redis    파일 → Redis(REDIS_URL) (같은 키는 덮어씀)
// 백업 파일에는 암호화된 자료와 함께 복호화 키(sys:dek)·비밀번호 해시가 들어 있으니 안전한 곳에 보관하세요.
'use strict';
const fs = require('fs'), path = require('path');
const ROOT = path.resolve(__dirname, '..');const STORAGE = path.resolve(ROOT, process.env.STORAGE_DIR || 'storage');
const [, , cmd, file, flag] = process.argv;
// .env 의 REDIS_URL 읽기
try{for (const line of fs.readFileSync(path.join(ROOT, '.env'), 'utf8').split(/\r?\n/)){const m = line.match(/^\s*(REDIS_URL)\s*=\s*(.*?)\s*$/);if (m && !process.env[m[1]]) process.env[m[1]] = m[2].replace(/^["']|["']$/g, '');}}catch(e){}
let RC = null;
const rd = args => {if (!RC){if (!process.env.REDIS_URL) throw new Error('REDIS_URL 이 없습니다 (.env 확인)');RC = require('./redisgw').createClient(process.env.REDIS_URL);}return RC.cmd(args);};
async function up(cmd){const r = await fetch(process.env.UPSTASH_URL, {method:'POST', headers:{Authorization:'Bearer ' + process.env.UPSTASH_TOKEN, 'Content-Type':'application/json'}, body:JSON.stringify(cmd)});const j = await r.json();if (j.error) throw new Error(j.error);return j.result;}
(async () => {
  if (cmd === 'export' && file){
    let dump;
    if (flag === '--redis'){
      dump = {v:1, at:Date.now(), H:{}, KV:{}, L:{}, EXP:{}};const keys = await rd(['KEYS', '*']);
      for (const k of keys){if (/^rl/.test(k)) continue;const t = await rd(['TYPE', k]);
        if (t === 'hash'){const f = await rd(['HGETALL', k]);dump.H[k] = {};for (let i = 0; i < f.length; i += 2) dump.H[k][f[i]] = f[i + 1];}
        else if (t === 'list') dump.L[k] = await rd(['LRANGE', k, '0', '-1']);else if (t === 'string') dump.KV[k] = await rd(['GET', k]);}
    } else if (flag === '--upstash'){
      if (!process.env.UPSTASH_URL || !process.env.UPSTASH_TOKEN) throw new Error('UPSTASH_URL, UPSTASH_TOKEN 환경변수를 넣으세요 (Vercel → Storage → 데이터베이스 → .env.local 탭의 KV_REST_API_URL / KV_REST_API_TOKEN)');
      dump = {v:1, at:Date.now(), H:{}, KV:{}, L:{}, EXP:{}};const keys = await up(['KEYS', '*']);
      for (const k of keys){if (/^rl/.test(k)) continue;const t = await up(['TYPE', k]);
        if (t === 'hash'){const f = await up(['HGETALL', k]);dump.H[k] = {};for (let i = 0; i < f.length; i += 2) dump.H[k][f[i]] = f[i + 1];}
        else if (t === 'list') dump.L[k] = await up(['LRANGE', k, '0', '-1']);else if (t === 'string') dump.KV[k] = await up(['GET', k]);}
    } else dump = JSON.parse(fs.readFileSync(path.join(STORAGE, 'store.json'), 'utf8'));
    fs.writeFileSync(file, JSON.stringify(dump), {mode:0o600});
    console.log(`백업 완료: ${file} · 컬렉션 ${Object.keys(dump.H).length}개 · 값 ${Object.keys(dump.KV).length}개 · 목록 ${Object.keys(dump.L).length}개`);
  } else if (cmd === 'import' && file && flag === '--redis'){
    const j = JSON.parse(fs.readFileSync(file, 'utf8'));let n = 0;
    for (const [k, v] of Object.entries(j.KV || {})){await rd(['SET', k, v]);n++;}
    for (const [k, h] of Object.entries(j.H || {})){await rd(['DEL', k]);const fl = Object.entries(h).flat();if (fl.length) await rd(['HSET', k, ...fl]);n++;}
    for (const [k, l] of Object.entries(j.L || {})){await rd(['DEL', k]);for (let i = 0; i < l.length; i += 500) await rd(['RPUSH', k, ...l.slice(i, i + 500)]);n++;}
    console.log(`Redis 복원 완료: 키 ${n}개`);
  } else if (cmd === 'import' && file){
    const j = JSON.parse(fs.readFileSync(file, 'utf8'));fs.mkdirSync(STORAGE, {recursive:true});
    const cur = path.join(STORAGE, 'store.json');if (fs.existsSync(cur)) fs.copyFileSync(cur, cur + '.before-import-' + Date.now());
    fs.writeFileSync(cur, JSON.stringify(Object.assign({v:1}, j, {at:Date.now()})), {mode:0o600});
    console.log(`복원 완료 → ${cur} (이전 파일은 .before-import-* 로 보관). 서버를 다시 시작하세요.`);
  } else {console.log('사용법: node server/backup.js export|import 파일.json [--upstash|--redis]');process.exit(1);}
})().then(() => {RC && RC.close();}).catch(e => {console.error('실패:', e.message);process.exit(1);});
