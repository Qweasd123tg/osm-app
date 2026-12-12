import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
const sandbox={window:{},TextEncoder};vm.createContext(sandbox);
vm.runInContext(fs.readFileSync(new URL('../app/src/main/assets/extension-storage.js',import.meta.url),'utf8'),sandbox);
const {create}=sandbox.window.SloiExtensionStorage;
const key='sloi-transport-presets',old=JSON.stringify({version:1,presets:[],activeId:null}),fresh=JSON.stringify({version:1,presets:[{id:'one'}],activeId:'one'});
const memory=()=>{const values=new Map();return{getItem:k=>values.get(k)??null,setItem:(k,v)=>values.set(k,v),values}};
const local=memory(),disk=memory();local.setItem(key,old);
let writes=0,fail=false;
const native={readExtensionState:k=>disk.getItem(k),writeExtensionState(k,v){writes++;if(fail)return false;disk.setItem(k,v);return true;}};
let store=create({native,fallback:local});
assert.equal(store.getItem(key),old);assert.equal(writes,1,'Legacy local state migrates once');
assert.equal(store.getItem(key),old);assert.equal(writes,1);
store.setItem(key,fresh);assert.equal(disk.getItem(key),fresh);
// Recreating both WebView and its local storage cannot lose committed presets.
store=create({native,fallback:memory()});assert.equal(store.getItem(key),fresh);
const stale=memory();stale.setItem(key,old);assert.equal(create({native,fallback:stale}).getItem(key),fresh);
fail=true;assert.throws(()=>store.setItem(key,old),/сохранить/);assert.equal(disk.getItem(key),fresh);
const count=writes;assert.throws(()=>store.setItem('arbitrary','x'),/Неизвестное/);
assert.throws(()=>store.getItem('__proto__'),/Неизвестное/);
assert.throws(()=>store.setItem(key,'я'.repeat(32769)),/объём/);assert.equal(writes,count);
const fallback=create({fallback:local});fallback.setItem(key,old);assert.equal(fallback.getItem(key),old);
assert.throws(()=>create().setItem(key,old),/недоступно/);
fail=false;create({native,fallback:{setItem(){throw Error('quota')}}}).setItem(key,fresh);assert.equal(disk.getItem(key),fresh,'Failed mirror cannot discard an acknowledged native commit');

// Migrate a real v1 place through both JS modules, then discard the WebView.
for (const filename of ['saved-places.js', 'journey-bookmarks.js']) {
  vm.runInContext(fs.readFileSync(new URL('../app/src/main/assets/' + filename, import.meta.url), 'utf8'), sandbox);
}
const placeKey = 'sloi-saved-places', journeyKey = 'sloi-saved-journeys';
const place = {id:'fav-1',role:'home',name:'Дом',address:'Невский, 20',latitude:59.9,longitude:30.3};
const previousPlaces = JSON.stringify({version:1,places:[place]});
local.setItem(placeKey, previousPlaces);
const storage = create({native,fallback:local});
const places = sandbox.window.SloiSavedPlaces.create({storage});
assert.equal(disk.getItem(placeKey), previousPlaces);
assert.equal(places.list()[0].pinned, false);
assert.equal(places.list()[0].categoryId, '');
const group = places.createCategory('Семья');
places.save({...place,categoryId:group.id});
places.setPinned(place.id,true);
const reopened = create({native,fallback:memory()});
const restored = sandbox.window.SloiSavedPlaces.create({storage:reopened});
assert.equal(restored.list()[0].categoryId,group.id);
assert.equal(restored.list()[0].pinned,true);
assert.equal(restored.categories()[0].name,'Семья');

const journeys = sandbox.window.SloiJourneyBookmarks.create({storage});
const trip = journeys.save({name:'Домой',from:null,to:place,mode:'transit',categoryId:group.id,pinned:true,
  preferences:{directOnly:true,sort:'duration',transportTypes:['bus'],departureTime:'12:00'}});
const recovered = sandbox.window.SloiJourneyBookmarks.create({storage:reopened});
assert.deepEqual(recovered.list()[0],trip);
assert.equal(recovered.list()[0].from,null);
assert.ok(!disk.getItem(journeyKey).includes('departureTime'));
const committed = disk.getItem(journeyKey);
fail=true;
assert.throws(()=>journeys.remove(trip.id),/сохранить/);
assert.equal(disk.getItem(journeyKey),committed);
assert.equal(local.getItem(journeyKey),committed);
assert.equal(journeys.list().length,1);
fail=false;
const exact = committed + ' '.repeat(192*1024 - new TextEncoder().encode(committed).length);
storage.setItem(journeyKey,exact);
assert.equal(reopened.getItem(journeyKey),exact);
const before = writes;
assert.throws(()=>storage.setItem(journeyKey,exact+' '),/объём/);
assert.throws(()=>fallback.setItem(journeyKey,'я'.repeat(96*1024+1)),/объём/);
local.setItem(journeyKey,exact+' ');
assert.throws(()=>fallback.getItem(journeyKey),/объём/);
assert.equal(writes,before);
console.log('Extension storage OK: v1 place migration, categories, pins, journey restart, failed-write isolation and UTF-8 limits');
