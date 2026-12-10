// 급식.shop 공유 DB 서버 — 공통 모듈
// 저장소: Upstash Redis (Vercel Storage 연동 시 KV_REST_API_URL / KV_REST_API_TOKEN 환경변수 자동 설정)
// 컬렉션마다 Redis 해시 하나(c:<컬렉션>)에 문서 id → JSON 으로 저장한다.
const crypto = require('crypto');

const URL_ = process.env.KV_REST_API_URL || process.env.UPSTASH_REDIS_REST_URL || '';
const TOKEN_ = process.env.KV_REST_API_TOKEN || process.env.UPSTASH_REDIS_REST_TOKEN || '';
const configured = () => !!(URL_ && TOKEN_);

// ── 저장 데이터 암호화 (AES-256-GCM) ──
// Vercel 환경변수 DATA_ENC_KEY (32바이트를 base64로) 가 있어야 데이터 읽기·쓰기를 허용한다.
// 키는 저장소(Redis)와 분리돼 있으므로, 저장소 내용이 새어도 키 없이는 읽을 수 없다.
// 키 위치: 환경변수 DATA_ENC_KEY(권장) → 없으면 저장소 첫 사용 때 자동 생성(sys:dek). 저장소만 연결하면 바로 쓸 수 있게
let DEK = (() => {try{const b = Buffer.from(process.env.DATA_ENC_KEY || '', 'base64');return b.length === 32 ? b : null;}catch(e){return null;}})();
const KEY_SRC = DEK ? 'env' : 'store';
async function dek(){
  if (DEK) return DEK;
  let v = await redis(['GET', 'sys:dek']);
  if (!v){await redis(['SET', 'sys:dek', crypto.randomBytes(32).toString('base64'), 'NX']);v = await redis(['GET', 'sys:dek']);}
  const b = Buffer.from(String(v), 'base64');if (b.length !== 32) throw new Error('bad_key');return DEK = b;
}
const encReady = () => configured();
function enc(obj){
  const iv = crypto.randomBytes(12);const c = crypto.createCipheriv('aes-256-gcm', DEK, iv);
  const ct = Buffer.concat([c.update(JSON.stringify(obj), 'utf8'), c.final()]);
  return 'e1:' + Buffer.concat([iv, c.getAuthTag(), ct]).toString('base64');
}
function dec(s){
  if (typeof s !== 'string') return null;
  if (!s.startsWith('e1:')) throw new Error('unencrypted_record'); // 암호화되지 않은 값은 위·변조로 보고 거부
  const b = Buffer.from(s.slice(3), 'base64');const d = crypto.createDecipheriv('aes-256-gcm', DEK, b.subarray(0, 12));d.setAuthTag(b.subarray(12, 28));
  return JSON.parse(Buffer.concat([d.update(b.subarray(28)), d.final()]).toString('utf8'));
}
const sha256 = s => crypto.createHash('sha256').update(s).digest('hex');

async function redis(cmd){
  const r = await fetch(URL_, {method:'POST', headers:{Authorization:'Bearer ' + TOKEN_, 'Content-Type':'application/json'}, body:JSON.stringify(cmd)});
  const j = await r.json();
  if (j.error) throw new Error('redis: ' + j.error);
  return j.result;
}
async function pipeline(cmds){
  if (!cmds.length) return [];
  const r = await fetch(URL_.replace(/\/$/, '') + '/pipeline', {method:'POST', headers:{Authorization:'Bearer ' + TOKEN_, 'Content-Type':'application/json'}, body:JSON.stringify(cmds)});
  const j = await r.json();
  return j.map(x => {if (x.error) throw new Error('redis: ' + x.error);return x.result;});
}

const COL_RE = /^[A-Za-z0-9_\-]{1,60}$/, ID_RE = /^[A-Za-z0-9_\-.~:@+]{1,200}$/;
function splitPath(p){const a = String(p || '').split('/');if (a.length !== 2 || !COL_RE.test(a[0]) || !ID_RE.test(a[1])) return null;return {col:a[0], id:a[1]};}

async function getDoc(col, id){await dek();const v = await redis(['HGET', 'c:' + col, id]);return v ? dec(v) : null;}
async function putDoc(col, id, data){await dek();await redis(['HSET', 'c:' + col, id, enc(data)]);}
async function delDoc(col, id){await redis(['HDEL', 'c:' + col, id]);}
async function listCol(col){
  await dek();const flat = await redis(['HGETALL', 'c:' + col]) || [];const out = [];
  for (let i = 0; i < flat.length; i += 2){try{out.push({id:flat[i], data:dec(flat[i + 1])});}catch(e){}}
  return out;
}

// ── 비밀번호 (브라우저의 pwHash 와 같은 PBKDF2-SHA256, base64) ──
function pwHash(pw, saltB64, iter){return crypto.pbkdf2Sync(String(pw), Buffer.from(saltB64, 'base64'), iter, 32, 'sha256').toString('base64');}
function newHash(pw){const salt = crypto.randomBytes(16).toString('base64');const iter = 150000;return {salt, iter, hash:pwHash(pw, salt, iter)};}
function checkPw(pw, rec){if (!rec || !rec.salt || !rec.hash) return false;const h = pwHash(pw, rec.salt, rec.iter || 150000);return crypto.timingSafeEqual(Buffer.from(h), Buffer.from(rec.hash));}

// ── 토큰 (HMAC 서명) ──
// 서명 키: AUTH_SECRET 환경변수 → 없으면 DATA_ENC_KEY에서 파생(저장소에 두지 않음) → 둘 다 없을 때만 저장소 값
let SECRET = process.env.AUTH_SECRET || null;
async function secret(){
  if (SECRET) return SECRET;
  return SECRET = crypto.createHmac('sha256', await dek()).update('gwfood-auth-secret-v1').digest('base64');
}
const b64u = b => Buffer.from(b).toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
async function sign(claims){const body = b64u(JSON.stringify(claims));const mac = b64u(crypto.createHmac('sha256', await secret()).update(body).digest());return body + '.' + mac;}
async function verify(tok){
  if (!tok || typeof tok !== 'string' || !tok.includes('.')) return null;
  const [body, mac] = tok.split('.');const want = b64u(crypto.createHmac('sha256', await secret()).update(body).digest());
  if (mac.length !== want.length || !crypto.timingSafeEqual(Buffer.from(mac), Buffer.from(want))) return null;
  try{const c = JSON.parse(Buffer.from(body.replace(/-/g, '+').replace(/_/g, '/'), 'base64').toString());if (!c.exp || Date.now() > c.exp) return null;return c;}catch(e){return null;}
}
// 로그인 확인: Authorization 헤더 또는 HttpOnly 세션 쿠키(gs). 회원 계정(uid)이면 지금도 사용 중인지·비밀번호가 바뀌지 않았는지(tv) 확인
function cookieTok(req){const m = String(req.headers.cookie || '').match(/(?:^|;\s*)gs=([^;]+)/);return m ? decodeURIComponent(m[1]) : null;}
async function who(req){
  const h = req.headers.authorization || '';const c = await verify(h.startsWith('Bearer ') ? h.slice(7) : cookieTok(req));
  if (!c) return null;
  if (c.uid){
    const u = await getDoc('users', c.uid).catch(() => null);if (!u || u.active === false || (u.tv || 0) !== (c.tv || 0)) return null;
    const pol = await secPolicy();
    // 같은 계정 동시 접속 차단: 마지막으로 로그인한 세션(sv)만 유효
    if (pol.single && u.sv && c.sv !== u.sv){req._kick = 'other_session';return null;}
    // 관리자 접속 허용 IP
    if (c.role === 'admin' && !ipAllowed(clientIp(req), pol)){req._kick = 'ip';return null;}
  }
  return c;
}
// 로그인이 필요한 응답 (끊긴 이유를 화면에 알려 준다)
function unauth(req, res){return send(res, 401, {error:'login', reason:req._kick || null});}

// ── 보안 정책 (센터 관리자가 회원 관리 > 보안 설정에서 바꿈) ──
// otpAdmin: 관리자 로그인 OTP 이중인증 · single: 같은 계정 동시 접속 차단 · adminIps: 관리자 접속 허용 IP(비우면 제한 없음)
// 환경변수 ADMIN_ALLOW_IPS(쉼표 구분)는 화면에서 지울 수 없는 고정 허용 목록
const POL_DEFAULT = {otpAdmin:true, single:true, adminIps:[]};
const ENV_IPS = String(process.env.ADMIN_ALLOW_IPS || '').split(',').map(x => x.trim()).filter(Boolean);
let POL = null, POL_AT = 0;
async function secPolicy(){
  if (POL && Date.now() - POL_AT < 20e3) return POL;
  let p = {};try{const v = await redis(['GET', 'sys:secpol']);if (v){await dek();p = dec(v) || {};}}catch(e){p = {};}
  POL = Object.assign({}, POL_DEFAULT, p);POL.envIps = ENV_IPS;POL_AT = Date.now();return POL;
}
async function setSecPolicy(p){
  await dek();const o = {otpAdmin:p.otpAdmin !== false, single:p.single !== false, adminIps:(p.adminIps || []).slice(0, 50)};
  await redis(['SET', 'sys:secpol', enc(o)]);POL = null;return secPolicy();
}
// IP 규칙: 1.2.3.4 · 1.2.3.0/24 · 1.2.3.* 형식
const IP_RULE = /^(\d{1,3}\.){3}(\d{1,3}|\*)(\/(\d|[12]\d|3[0-2]))?$|^[0-9a-f]{0,4}(:[0-9a-f]{0,4}){2,7}$/i;
function ip4n(ip){const a = ip.split('.').map(Number);return a.length === 4 && a.every(x => x >= 0 && x <= 255) ? ((a[0] << 24) >>> 0) + (a[1] << 16) + (a[2] << 8) + a[3] : null;}
function ipMatch(ip, rule){
  ip = String(ip || '').replace(/^::ffff:/, '');rule = String(rule || '').trim();if (!ip || !rule) return false;
  if (rule.endsWith('.*')) return ip.startsWith(rule.slice(0, -1));
  if (rule.includes('/')){const [base, bits] = rule.split('/');const a = ip4n(ip), b = ip4n(base);if (a == null || b == null) return false;const m = +bits === 0 ? 0 : (~0 << (32 - +bits)) >>> 0;return ((a & m) >>> 0) === ((b & m) >>> 0);}
  return ip.toLowerCase() === rule.toLowerCase();
}
function ipAllowed(ip, pol){const list = [...(pol.adminIps || []), ...(pol.envIps || [])];return !list.length || list.some(r => ipMatch(ip, r));}

// ── OTP (RFC 6238 TOTP: 30초, 6자리, SHA-1 — Google Authenticator·Microsoft Authenticator 등) ──
const B32 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
function b32enc(buf){let bits = 0, v = 0, out = '';for (const x of buf){v = (v << 8) | x;bits += 8;while (bits >= 5){out += B32[(v >>> (bits - 5)) & 31];bits -= 5;}}if (bits > 0) out += B32[(v << (5 - bits)) & 31];return out;}
function b32dec(s){s = String(s).replace(/[\s=]/g, '').toUpperCase();let bits = 0, v = 0;const out = [];for (const ch of s){const i = B32.indexOf(ch);if (i < 0) continue;v = (v << 5) | i;bits += 5;if (bits >= 8){out.push((v >>> (bits - 8)) & 255);bits -= 8;}}return Buffer.from(out);}
function totpNew(){return b32enc(crypto.randomBytes(20));}
function totpAt(secret, step){
  const b = Buffer.alloc(8);b.writeUInt32BE(Math.floor(step / 2 ** 32), 0);b.writeUInt32BE(step >>> 0, 4);
  const h = crypto.createHmac('sha1', b32dec(secret)).update(b).digest();const o = h[h.length - 1] & 15;
  return String(((h.readUInt32BE(o) & 0x7fffffff) % 1e6)).padStart(6, '0');
}
// 맞으면 사용한 시간 단계를 돌려준다 (앞뒤 30초 허용, 이미 쓴 번호는 다시 못 씀)
function totpCheck(secret, code, lastStep){
  code = String(code || '').replace(/\s/g, '');if (!/^\d{6}$/.test(code) || !secret) return -1;
  const now = Math.floor(Date.now() / 30000);
  for (const d of [0, -1, 1]){const st = now + d;if (lastStep && st <= lastStep) continue;
    if (crypto.timingSafeEqual(Buffer.from(totpAt(secret, st)), Buffer.from(code))) return st;}
  return -1;
}
function otpUri(secret, id){return `otpauth://totp/${encodeURIComponent('강원 먹거리 이음:' + id)}?secret=${secret}&issuer=${encodeURIComponent('강원 먹거리 이음')}&algorithm=SHA1&digits=6&period=30`;}
const SESSION_MS = 12 * 3600e3;
// 자체 설치형을 내부망 http 로 시험할 때만 COOKIE_INSECURE=1 (운영은 https 권장)
function sessionCookie(tok, maxAgeS){return `gs=${encodeURIComponent(tok)}; Path=/; HttpOnly;${process.env.COOKIE_INSECURE === '1' ? '' : ' Secure;'} SameSite=Lax; Max-Age=${maxAgeS}`;}
const ID_OK = /^[a-z0-9][a-z0-9._-]{2,31}$/;
const ROLES = ['admin', 'staff', 'viewer', 'sup', 'driver', 'school'];
// 비밀번호 규칙: 영문·숫자·특수문자를 모두 섞어 10자 이상 (보안성 검토 기준)
function pwOk(pw){pw = String(pw || '');return pw.length >= 10 && pw.length <= 128 && /[A-Za-z]/.test(pw) && /[0-9]/.test(pw) && /[^A-Za-z0-9]/.test(pw);}
const PW_RULE = '영문·숫자·특수문자를 모두 섞어 10자 이상';
const LOCK_FAILS = 5;                 // 연속 실패 시 계정 잠금 (관리자 해제)
const PW_MAX_AGE = 90 * 864e5;        // 비밀번호 사용 기간 90일
// 서버에서 만드는 임시 비밀번호 (헷갈리는 글자 제외, 영문 대·소문자·숫자·특수문자 포함)
function tempPw(){
  const U = 'ABCDEFGHJKLMNPQRSTUVWXYZ', L = 'abcdefghjkmnpqrstuvwxyz', D = '23456789', S = '!@#$%*?';
  const pick = a => a[crypto.randomInt(a.length)];
  const chars = [pick(U), pick(L), pick(D), pick(S)];const all = U + L + D;
  while (chars.length < 12) chars.push(pick(all));
  for (let i = chars.length - 1; i > 0; i--){const j = crypto.randomInt(i + 1);[chars[i], chars[j]] = [chars[j], chars[i]];}
  return chars.join('');
}
const clip = (v, n) => String(v == null ? '' : v).replace(/[\u0000-\u001f]/g, ' ').trim().slice(0, n);
// 계정 부가 정보: 소속·연락처·메모·사용 기한
function profile(b, prev){
  prev = prev || {};const o = {};
  o.org = b.org != null ? clip(b.org, 60) : (prev.org || '');
  o.phone = b.phone != null ? clip(b.phone, 20).replace(/[^0-9+\-() ]/g, '') : (prev.phone || '');
  o.memo = b.memo != null ? clip(b.memo, 200) : (prev.memo || '');
  if (b.expiresAt !== undefined){const t = b.expiresAt ? Number(new Date(b.expiresAt)) : null;o.expiresAt = t && isFinite(t) ? t : null;}
  else o.expiresAt = prev.expiresAt || null;
  return o;
}
function publicUser(id, u){return {id, name:u.name || '', role:u.role, sup:u.sup || null, driverId:u.driverId || null, sid:u.sid || null, active:u.active !== false, mustChange:!!u.mustChange,
  createdAt:u.createdAt || null, lastLogin:u.lastLogin || null, lastIp:u.lastIp || null, by:u.by || null, updatedAt:u.updatedAt || null,
  org:u.org || '', phone:u.phone || '', memo:u.memo || '', expiresAt:u.expiresAt || null,
  locked:!!u.lockedAt, lockedAt:u.lockedAt || null, fails:u.fail || 0, pwAt:u.pwAt || null, otpOn:!!u.otpOn};}

// 로그인 시도 제한: 같은 IP·계정 10분에 10회
// 같은 IP·계정 10분 10회, 같은 계정(모든 IP 합산) 10분 30회. IP는 Vercel이 넣는 값만 사용(위조 불가)
function clientIp(req){return String(req.headers['x-vercel-forwarded-for'] || req.headers['x-real-ip'] || '').split(',')[0].trim() || 'x';}
async function rateOk(req, key){
  const k1 = 'rl:' + clientIp(req) + ':' + key, k2 = 'rla:' + key;
  const [n1, , n2] = await pipeline([['INCR', k1], ['EXPIRE', k1, 600], ['INCR', k2], ['EXPIRE', k2, 600]]);return n1 <= 10 && n2 <= 30;
}
// 최초 관리자 설정 코드(환경변수 ADMIN_SETUP_CODE) — 저장소를 먼저 연 사람이 관리자를 가로채지 못하게
// 최초 설정 코드: 환경변수 ADMIN_SETUP_CODE 가 있으면 그것, 없으면 발급해 둔 코드(여기에는 SHA-256 값만 둠)
const SETUP_HASH = 'ed01dc314e921301fe34e0ea319f8bf357ab693271b96091f264be02e8a7b66b';
function setupCodeOk(code){if (!code) return false;
  const a = crypto.createHash('sha256').update(String(code).trim().toUpperCase()).digest();
  const b = process.env.ADMIN_SETUP_CODE ? crypto.createHash('sha256').update(String(process.env.ADMIN_SETUP_CODE).trim().toUpperCase()).digest() : Buffer.from(SETUP_HASH, 'hex');
  return crypto.timingSafeEqual(a, b);}

async function body(req){
  if (req.body && typeof req.body === 'object') return req.body;
  if (typeof req.body === 'string'){try{return JSON.parse(req.body);}catch(e){return {};}}
  const chunks = [];for await (const c of req) chunks.push(c);try{return JSON.parse(Buffer.concat(chunks).toString() || '{}');}catch(e){return {};}
}
function send(res, code, obj){res.statusCode = code;res.setHeader('Content-Type', 'application/json; charset=utf-8');res.setHeader('Cache-Control', 'no-store');res.end(JSON.stringify(obj));}

// ── 변경 원장 (블록체인식 해시 체인) ──
// 모든 쓰기를 한 줄씩 원장에 남긴다. 각 블록 = 직전 블록 해시 + 이번 변경(컬렉션·문서·작업·작성자·문서 내용 해시·시각)의 HMAC 서명.
// 블록 해시 = SHA1(직전 해시 | 내용) — Redis 안에서 원자적으로 이어 붙여 순서가 꼬이지 않는다.
// 서버 비밀키가 있어야 서명을 만들 수 있으므로, 저장소에 접근한 누군가가 기록을 고치거나 끼워 넣으면 검증에서 드러난다.
const LEDGER_LUA = "local h = redis.call('GET', KEYS[1]) or 'GENESIS' local n = sha1hex(h .. '|' .. ARGV[1]) redis.call('RPUSH', KEYS[2], n .. '|' .. h .. '|' .. ARGV[1]) redis.call('SET', KEYS[1], n) return n";
async function ledger(entry){
  const body = JSON.stringify(entry);const mac = crypto.createHmac('sha256', await secret()).update(body).digest('hex');
  return redis(['EVAL', LEDGER_LUA.replace('sha1hex', 'redis.sha1hex'), '2', 'sys:ledger_head', 'sys:ledger', mac + '|' + body]);
}
async function ledgerVerify(){
  const rows = await redis(['LRANGE', 'sys:ledger', '0', '-1']) || [];const key = await secret();
  let prev = 'GENESIS', i = 0;
  for (const r of rows){
    const p1 = r.indexOf('|'), p2 = r.indexOf('|', p1 + 1);const h = r.slice(0, p1), ph = r.slice(p1 + 1, p2), payload = r.slice(p2 + 1);
    const p3 = payload.indexOf('|');const mac = payload.slice(0, p3), body = payload.slice(p3 + 1);
    const okLink = ph === prev, okHash = crypto.createHash('sha1').update(ph + '|' + payload).digest('hex') === h;
    const okMac = crypto.createHmac('sha256', key).update(body).digest('hex') === mac;
    if (!okLink || !okHash || !okMac) return {ok:false, n:rows.length, brokenAt:i, reason:!okLink ? '연결 끊김' : !okHash ? '해시 불일치' : '서명 불일치'};
    prev = h;i++;
  }
  const head = await redis(['GET', 'sys:ledger_head']);
  return {ok:head == null ? rows.length === 0 : head === prev, n:rows.length, head:prev};
}
async function ledgerTail(n){
  const rows = await redis(['LRANGE', 'sys:ledger', String(-n), '-1']) || [];
  return rows.map(r => {const p1 = r.indexOf('|'), p2 = r.indexOf('|', p1 + 1);const payload = r.slice(p2 + 1);const body = payload.slice(payload.indexOf('|') + 1);let e = {};try{e = JSON.parse(body);}catch(x){}return Object.assign({hash:r.slice(0, p1)}, e);}).reverse();
}

module.exports = {unauth, secPolicy, setSecPolicy, ipAllowed, ipMatch, IP_RULE, totpNew, totpCheck, totpAt, otpUri, dek, KEY_SRC, cookieTok, SESSION_MS, sessionCookie, ID_OK, ROLES, pwOk, PW_RULE, LOCK_FAILS, PW_MAX_AGE, tempPw, profile, clip, clientIp, publicUser, setupCodeOk, encReady, sha256, ledger, ledgerVerify, ledgerTail, configured, redis, pipeline, splitPath, getDoc, putDoc, delDoc, listCol, newHash, checkPw, sign, verify, who, rateOk, body, send, COL_RE};
