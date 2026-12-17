// 상용 DBMS(Redis) 연결 — REDIS_URL 이 있으면 내장 저장소 대신 Redis 서버를 쓴다
//   예) REDIS_URL=redis://:비밀번호@127.0.0.1:6379/0
//   Redis Open Source 8.x(무료, Redis Ltd. 상용판 Redis Software 와 같은 명령 체계) 또는 Redis Software 모두 사용 가능
//   API 코드(api/_lib/core.js)는 Upstash 와 같은 REST 형식으로 명령을 보내므로, 이 모듈이 서버 내부(127.0.0.1)에서
//   같은 형식을 받아 Redis 프로토콜(RESP)로 옮겨 준다. 추가 설치 패키지 없음.
'use strict';
const net = require('net'), http = require('http'), crypto = require('crypto');

function enc(args){
  const parts = [Buffer.from(`*${args.length}\r\n`)];
  for (const a of args){const b = Buffer.from(a == null ? '' : String(a), 'utf8');parts.push(Buffer.from(`$${b.length}\r\n`), b, Buffer.from('\r\n'));}
  return Buffer.concat(parts);
}

// 아주 작은 RESP 클라이언트 (요청 순서대로 응답을 받음)
function createClient(url){
  const u = new URL(url || 'redis://127.0.0.1:6379');
  const opt = {host:u.hostname || '127.0.0.1', port:+(u.port || 6379), pw:decodeURIComponent(u.password || ''), user:decodeURIComponent(u.username || ''), db:+(u.pathname || '/0').slice(1) || 0};
  let sock = null, buf = Buffer.alloc(0), q = [], ready = null;
  function parse(b, i){
    if (i >= b.length) return null;
    const t = String.fromCharCode(b[i]), e = b.indexOf('\r\n', i);if (e < 0) return null;
    const line = b.toString('utf8', i + 1, e);
    if (t === '+') return [line, e + 2];
    if (t === '-') return [new Error(line), e + 2];
    if (t === ':') return [+line, e + 2];
    if (t === '$'){const n = +line;if (n < 0) return [null, e + 2];if (b.length < e + 2 + n + 2) return null;return [b.toString('utf8', e + 2, e + 2 + n), e + 4 + n];}
    if (t === '*'){const n = +line;if (n < 0) return [null, e + 2];const out = [];let j = e + 2;
      for (let k = 0; k < n; k++){const r = parse(b, j);if (!r) return null;out.push(r[0] instanceof Error ? r[0].message : r[0]);j = r[1];}
      return [out, j];}
    throw new Error('RESP 해석 실패');
  }
  function onData(d){
    buf = Buffer.concat([buf, d]);
    for (;;){const r = parse(buf, 0);if (!r) break;buf = buf.subarray(r[1]);const w = q.shift();if (w) (r[0] instanceof Error ? w.rej(r[0]) : w.res(r[0]));}
  }
  function raw(args){return new Promise((res, rej) => {q.push({res, rej});sock.write(enc(args));});}
  function connect(){
    if (ready) return ready;
    ready = new Promise((res, rej) => {
      sock = net.createConnection({host:opt.host, port:opt.port}, async () => {
        try{
          if (opt.pw) await raw(opt.user ? ['AUTH', opt.user, opt.pw] : ['AUTH', opt.pw]);
          if (opt.db) await raw(['SELECT', opt.db]);
          res();
        }catch(e){rej(e);}
      });
      sock.setNoDelay(true);sock.on('data', onData);
      const fail = e => {const err = e instanceof Error ? e : new Error('Redis 연결이 끊겼습니다');q.splice(0).forEach(w => w.rej(err));ready = null;buf = Buffer.alloc(0);rej(err);};
      sock.on('error', fail);sock.on('close', () => fail());
    });
    return ready;
  }
  return {opt, async cmd(args){await connect();return raw(args.map(x => x == null ? '' : String(x)));}, close(){try{sock && sock.end();}catch(e){}}};
}

// core.js 가 보내는 REST 형식(/ 와 /pipeline, Bearer 토큰)을 Redis 로 중계
function createRedisGateway(url){
  const cli = createClient(url);
  const token = crypto.randomBytes(24).toString('hex');
  const srv = http.createServer((qq, rr) => {
    let b = '';qq.on('data', c => {b += c;if (b.length > 8e6) qq.destroy();});
    qq.on('end', async () => {
      rr.setHeader('Content-Type', 'application/json');
      if ((qq.headers.authorization || '') !== 'Bearer ' + token){rr.statusCode = 401;return rr.end(JSON.stringify({error:'unauthorized'}));}
      let c;try{c = JSON.parse(b);}catch(e){rr.statusCode = 400;return rr.end(JSON.stringify({error:'bad json'}));}
      const one = async x => {try{return {result:await cli.cmd(x)};}catch(e){return {error:e.message};}};
      try{rr.end(JSON.stringify(qq.url.startsWith('/pipeline') ? await Promise.all(c.map(one)) : await one(c)));}
      catch(e){rr.statusCode = 500;rr.end(JSON.stringify({error:e.message}));}
    });
  });
  return {
    token, client:cli,
    async listen(){await cli.cmd(['PING']);return new Promise(res => srv.listen(0, '127.0.0.1', () => res(`http://127.0.0.1:${srv.address().port}`)));},
  };
}

module.exports = {createClient, createRedisGateway};
