import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const source=fs.readFileSync(new URL('../app/src/main/assets/modules/bundled.js',import.meta.url),'utf8');
const plain=value=>JSON.parse(JSON.stringify(value));
const row=(Id, Title, TransportType='bus', LongName='')=>({Id, Title, Entity:'route', Data:JSON.stringify({TransportType,LongName})});
function load(fetch) {
  const context={window:{fetch},AbortController,URL,URLSearchParams,TextDecoder,setTimeout,clearTimeout};
  vm.createContext(context);vm.runInContext(source,context);
  return context.window.SloiBundledModules;
}

const requests=[];
const api=load(async(value,options)=>{
  const url=new URL(value);
  requests.push({url,options});
  if (url.pathname==='/api/visary/operator/route') {
    assert.equal(options.method,'POST');
    const form=new URLSearchParams(options.body);
    assert.equal(form.get('transportTypes'),'tram');
    assert.equal(form.get('routeShortName'),'А');
    return new Response(JSON.stringify([{Id:'1125',ShortName:'А',TransportType:'tram'},{Id:'7726',ShortName:'А.',TransportType:'tram'}]));
  }
  assert.equal(url.pathname,'/api/visary/content/search');
  assert.equal(options.method,'GET');
  const number=url.searchParams.get('text');
  if (number==='9999') return new Response(null,{status:204});
  if (number==='335А') return new Response(JSON.stringify([row(1542,'335А')]));
  if (number==='3КР') return new Response(JSON.stringify([row(1663,'3КР')]));
  if (number==='315.') return new Response(JSON.stringify([row(1351,'315'),row(9109,'315.')]));
  if (number==='26') return new Response(JSON.stringify([row(26,'26','bus','Вокзал — метро')]));
  assert.equal(number,'45');
  return new Response(JSON.stringify([
    ...Array.from({length:8},(_,i)=>row(i+200,`45${i}`)),
    row(1135,'45','tram','Купчино — пр. Юрия Гагарина'),row(1103,'45','trolley'),row(1680,'45'),
    row(1135,'45','tram'),row(1681,'45','bus','Изменённый маршрут'),
    row(null,'45','tram'),{...row(101,'45'),Entity:'stop'},{...row(102,'45'),Data:'broken'},row(104,'145'),
  ]));
});
const definitions=[];api.register({register:manifest=>definitions.push(manifest)});
assert.deepEqual(definitions.map(x=>x.id),['spb-bus'],'Transport extension keeps the existing persisted identifier');
assert.equal(api.controls['coordinate-grid'],undefined);assert.equal(api.gridGeometry,undefined);
const provider=api.searchProviders[0];assert.equal(provider.moduleId,'spb-bus');
assert.equal((await provider.search('Невский')).length,0);assert.equal((await provider.search('ул 26')).length,0);assert.equal(requests.length,0);

const generic=await provider.search('45');
assert.equal(generic.length,6);
assert.deepEqual(plain(generic.slice(0,4).map(result=>[result.transportType,result.settings.route,result.settings.routeId])),[
  ['tram','45','1135'],['trolley','45','1103'],['bus','45','1680'],['bus','45','1681'],
],'Exact numbers and distinct provider routes come first, even if the server gives prefixes first');
assert.equal(generic[0].title,'Трамвай 45');
assert.equal(generic[0].subtitle,'Купчино — пр. Юрия Гагарина');
assert.equal(generic[0].settings.color,'#eb5a2b');
assert.equal(generic[0].moduleId,'spb-bus');
for (const [query, id] of [['Трамвай №45','1135'],['tram45','1135'],['Тб 45','1103'],['Троллейбус45','1103'],['trolleybus45','1103'],['а45','1680']]) {
  assert.equal((await provider.search(query))[0].settings.routeId,id);
}
await provider.search('№ 45');
assert.equal(requests.length,1,'Typed and bare number searches reuse one catalog response');
assert.equal((await provider.search('автобус26'))[0].title,'Автобус 26');
assert.equal((await provider.search('335a'))[0].settings.route,'335А');
assert.equal((await provider.search('3 KP'))[0].settings.route,'3КР');
assert.equal((await provider.search('315.'))[0].settings.routeId,'9109');
assert.equal((await provider.search('9999')).length,0,'A no-content reply yields no routes');
assert.deepEqual(plain((await provider.search('трамвай A')).map(result=>result.settings.route)),['А','А.']);
assert.equal((await provider.search('А'))[0].settings.routeId,'1125');
assert.equal((await provider.search('автобус А')).length,0);

let abortedSignal;
const pending=load((_url,options)=>new Promise((_resolve,reject)=>{
  abortedSignal=options.signal;options.signal.addEventListener('abort',()=>reject(new Error('canceled')));
}));
const controller=new AbortController();
const promise=pending.searchProviders[0].search('26',{signal:controller.signal});
controller.abort();
await assert.rejects(promise,{name:'AbortError'});assert(abortedSignal.aborted);
console.log('Transport search OK: all modes, aliases, exact-number priority, distinct IDs, cache, empty results and cancellation');
