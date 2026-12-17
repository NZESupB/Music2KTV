const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

const source = readFileSync(path.resolve(__dirname, '../../main/assets/phone/app.js'), 'utf8');
// 使用生产函数和可控请求，让响应顺序独立于定时器与网络。
function functionSource(name) {
  const match = source.match(new RegExp(`^(?:async )?function ${name}\\([^]*?^}`, 'm'));
  assert.ok(match, `缺少生产函数 ${name}`);
  return match[0];
}
function harness() {
  const nodes = new Map();
  const node = id => {
    if (!nodes.has(id)) nodes.set(id, {value:'', hidden:false, textContent:'', className:'',
      classList:{toggle(){}}, setAttribute(){}, replaceChildren(){}, append(){}});
    return nodes.get(id);
  };
  const requests = [];
  const context = vm.createContext({
    AbortController, Error, TypeError, SyntaxError, Map, Promise,
    setTimeout: () => 1, clearTimeout(){},
    document:{querySelector:node}, $:node,
    saveStorage(){}, renderQueue(){}, renderPlayer(){}, updateButtons(){},
    songResult:song=>song, empty:()=>({}), loadSources(){},
    fetch:(url,options)=>new Promise((resolve,reject)=>requests.push({url,options,resolve,reject})),
  });
  vm.runInContext(`let token='测试配对', connected=true, page='songs', state={},queue=[], refreshGeneration=0,searchGeneration=0,songCount=0,libraryLoaded=true; const pageSize=100; const pages={songs:'手机点歌'}; class ConnectionError extends Error {}\n` +
    ['connection','handleConnectionError','api','search','refresh'].map(functionSource).join('\n'), context);
  const run = code => vm.runInContext(code, context);
  const respond = (index,data,status=200) => requests[index].resolve({status,ok:status<400,json:async()=>data});
  const fail = index => requests[index].reject(new TypeError('测试连接失败'));
  const snapshot = () => run('({connected,token,state,queue})');
  return {run,respond,fail,snapshot,requests,node};
}

test('旧搜索超时不会关闭新搜索页面或确认框', async () => {
  const h=harness();
  h.node('query').value='A'; const a=h.run('search()');
  h.node('query').value='AB'; const ab=h.run('search()');
  h.respond(1,[]); await ab;
  h.node('sheet').open=true; h.node('sheet').close=()=>assert.fail('过期搜索关闭确认框');
  h.fail(0); await a;
  assert.equal(h.snapshot().connected,true);
});
for (const lateFailure of [false,true]) test(`旧轮询${lateFailure?'失败':'成功'}不会覆盖新快照`, async () => {
  const h=harness(); const old=h.run('refresh()'); const latest=h.run('refresh()');
  h.respond(2,{title:'新快照'}); h.respond(3,[]); await latest;
  if(lateFailure)h.fail(0); else h.respond(0,{title:'旧快照'});
  h.respond(1,[]); await old;
  assert.equal(h.snapshot().connected,true);
  assert.equal(h.snapshot().state.title,'新快照');
});
test('过期请求返回 401 仍立即使配对失效', async () => {
  const h=harness(); const old=h.run('search()'); const latest=h.run('search()');
  h.respond(1,[]); await latest; h.respond(0,{error:'失配'},401); await old;
  assert.equal(h.snapshot().token,''); assert.equal(h.snapshot().connected,false);
});
test('当前搜索失败离线，重新同步成功恢复连接', async () => {
  const h=harness(); const current=h.run('search()'); h.fail(0); await current;
  assert.equal(h.snapshot().connected,false);
  const retry=h.run('refresh()'); h.respond(1,{title:'恢复'});h.respond(2,[]);await retry;
  assert.equal(h.snapshot().connected,true);
});
test('当前轮询失败离线并向调用者暴露错误', async () => {
  const h=harness(); const current=h.run('refresh()'); h.fail(0);h.respond(1,[]);
  await assert.rejects(current); assert.equal(h.snapshot().connected,false);
});

test('旧搜索成功不能替换新搜索结果', async () => {
  const h = harness();
  const titles = [];
  h.node('song-list').append = (...rows) => titles.push(...rows.map(row => row.title));
  h.node('query').value = 'A';
  const old = h.run('search()');
  h.node('query').value = 'AB';
  const latest = h.run('search()');
  h.respond(1, [{ title: 'AB 的结果' }]);
  await latest;
  h.respond(0, [{ title: 'A 的旧结果' }]);
  await old;
  assert.deepEqual(titles, ['AB 的结果']);
});
