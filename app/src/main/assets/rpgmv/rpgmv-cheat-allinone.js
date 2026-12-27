/*! mHook RPGMV 注入载荷 (mvzhookScript 版)
 * ===========================================================================
 * 结构：adapter（引擎适配/动态参数名） + c77 菜单核心（标题：同能通用功能菜单夏糜版）
 * 由 TN 的 mvzhookScript 机制注入到 iframe（游戏上下文），因此是「原始脚本」。
 * 注意：不可加顶层 'use strict' —— 核心依赖隐式全局赋值（Cheat_Menu = {}）。
 * 已剔除 04_param_names（硬编码参数名会覆盖 adapter 的动态推导）。
 * 生成时间：2026-10-09 21:08:58
 * ===========================================================================
 */
/*!
 * RPGMV Cheat Menu — Adapter: 引擎适配层
 * ---------------------------------------------------------------------------
 * 目标：把与具体游戏无关的「数据来源」「参数名」「能力探测」从 core 中抽离，
 * 使 core 可跨 RPG Maker MV/MZ 游戏复用。
 *
 * 暴露：
 *   window.RPGMVCheatAdapter = {
 *     version, getParamNames(), capabilities, refresh(), onReady(cb), diag()
 *   }
 *
 * 设计要点：
 *  - 所有引擎对象访问都加 typeof / 存在性守卫，缺失时降级而非抛错。
 *  - 不修改任何游戏对象原型，只读。
 */
(function () {
  'use strict';

  var DEFAULT_PARAM_NAMES = ['最大HP', '最大MP', '攻击力', '防御力', '魔法攻击', '魔法防御', '敏捷', '幸运'];

  var state = {
    version: '1.0',
    ready: false,
    paramNames: DEFAULT_PARAM_NAMES.slice(),
    paramSource: 'default',
    capabilities: {},
    readyCallbacks: [],
    lastError: null
  };

  /* ---------------------------------------------------------------- 工具 */
  function has(obj, key) {
    return obj != null && Object.prototype.hasOwnProperty.call(obj, key);
  }

  function isObj(v) {
    return v !== null && typeof v === 'object';
  }

  function safe(fn, fallback) {
    try {
      return fn();
    } catch (e) {
      state.lastError = String(e && e.message || e);
      return fallback;
    }
  }

  /* -------------------------------------------------- 参数名动态推导 */
  /**
   * RPG Maker MV/MZ 标准：$dataSystem.parameters 是 8 个参数名数组。
   * 若游戏使用自定义参数名，这里能自动跟随，替换硬编码的 __HUAMEI_PARAM_NAMES。
   */
  function deriveParamNames() {
    var sys = safe(function () { return window.$dataSystem; }, null);
    if (isObj(sys) && Array.isArray(sys.parameters) && sys.parameters.length) {
      var names = [];
      for (var i = 0; i < 8; i++) {
        var v = sys.parameters[i];
        names.push((typeof v === 'string' && v.trim()) ? v.trim() : DEFAULT_PARAM_NAMES[i]);
      }
      return { names: names, source: 'dataSystem.parameters' };
    }
    return { names: DEFAULT_PARAM_NAMES.slice(), source: 'default' };
  }

  /* ------------------------------------------------------ 能力探测 */
  /**
   * 探测当前游戏支持哪些菜单功能，供 core 决定是否禁用按钮。
   * 全部为「读取存在性」，不调用任何有副作用的接口。
   */
  function probeCapabilities() {
    var caps = {};

    caps.engine = (function () {
      if (isObj(safe(function () { return window.$dataSystem; }, null))) return 'MV';
      if (typeof window.SceneManager !== 'undefined' && typeof window.SceneManager.goto === 'function') return 'MZ';
      return 'unknown';
    })();

    caps.party        = isObj(safe(function () { return window.$gameParty; }, null));
    caps.actors       = !!safe(function () { return window.$dataActors; }, null);
    caps.map          = isObj(safe(function () { return window.$gameMap; }, null));
    caps.mapInfos     = !!safe(function () { return window.$dataMapInfos; }, null);
    caps.variables    = isObj(safe(function () { return window.$gameVariables; }, null));
    caps.switches     = isObj(safe(function () { return window.$gameSwitches; }, null));
    caps.selfSwitches = isObj(safe(function () { return window.$gameSelfSwitches; }, null));
    caps.items        = !!safe(function () { return window.$dataItems; }, null);
    caps.weapons      = !!safe(function () { return window.$dataWeapons; }, null);
    caps.armors       = !!safe(function () { return window.$dataArmors; }, null);
    caps.skills       = !!safe(function () { return window.$dataSkills; }, null);
    caps.states       = !!safe(function () { return window.$dataStates; }, null);
    caps.classes      = !!safe(function () { return window.$dataClasses; }, null);

    // 可选扩展（非标；缺失时对应按钮应隐藏，而不是报错）
    caps.fog          = !!(safe(function () { return window.$gameMap; }, null) &&
                           typeof window.$gameMap.clearFog === 'function');
    caps.cgFlags      = has(safe(function () { return window.$gameSystem; }, null), '_cgFlags');

    // 战斗系统
    caps.battle       = isObj(safe(function () { return window.BattleManager; }, null)) ||
                        typeof window.BattleManager !== 'undefined';
    caps.sceneBattle  = typeof window.Scene_Battle !== 'undefined';

    // 存档
    caps.save         = typeof window.DataManager !== 'undefined' &&
                        typeof window.DataManager.saveGame === 'function';
    caps.load         = typeof window.DataManager !== 'undefined' &&
                        typeof window.DataManager.loadGame === 'function';

    return caps;
  }

  /* ---------------------------------------------------------- 就绪等待 */
  function isDataReady() {
    // 数据管理器就绪且数据库已加载
    if (typeof window.DataManager === 'undefined') return false;
    if (!isObj(safe(function () { return window.$dataSystem; }, null))) return false;
    if (!safe(function () { return window.$dataActors; }, null)) return false;
    return true;
  }

  function refresh() {
    var r = deriveParamNames();
    state.paramNames = r.names;
    state.paramSource = r.source;
    state.capabilities = probeCapabilities();
    // core 运行期实时读取该全局，刷新即可生效
    window.__HUAMEI_PARAM_NAMES = state.paramNames;
    window.RPGMVCheatParamNames = state.paramNames;
    return state;
  }

  function fireReady() {
    state.ready = true;
    var cbs = state.readyCallbacks.slice();
    state.readyCallbacks.length = 0;
    for (var i = 0; i < cbs.length; i++) {
      try { cbs[i](state); } catch (e) { state.lastError = String(e); }
    }
  }

  /**
   * 等待引擎数据就绪后回调。已就绪则同步触发（异步化，保证调用方顺序稳定）。
   */
  function onReady(cb) {
    if (typeof cb !== 'function') return;
    if (state.ready) { setTimeout(function () { cb(state); }, 0); return; }
    state.readyCallbacks.push(cb);
  }

  function startWatch() {
    // 先立即刷新一次（可能有游戏已经加载完）
    refresh();
    if (isDataReady()) { fireReady(); return; }

    var tries = 0;
    var timer = setInterval(function () {
      tries++;
      refresh();
      if (isDataReady()) {
        clearInterval(timer);
        fireReady();
        return;
      }
      // 超时兜底：60s 后强制放行（避免某些游戏结构差异导致永久等待）
      if (tries > 600) {
        clearInterval(timer);
        fireReady();
      }
    }, 100);
  }

  function diag() {
    return {
      version: state.version,
      ready: state.ready,
      paramNames: state.paramNames.slice(),
      paramSource: state.paramSource,
      capabilities: Object.assign({}, state.capabilities),
      lastError: state.lastError
    };
  }

  /* ------------------------------------------------------------ 导出 */
  window.RPGMVCheatAdapter = {
    version: state.version,
    getParamNames: function () { return state.paramNames.slice(); },
    get paramNames() { return state.paramNames; },
    get capabilities() { return state.capabilities; },
    get ready() { return state.ready; },
    refresh: refresh,
    onReady: onReady,
    diag: diag,
    DEFAULT_PARAM_NAMES: DEFAULT_PARAM_NAMES.slice()
  };

  // 立刻接管 core 期望的全局变量
  refresh();
  startWatch();

  window.RPGMVCheatLoader = window.RPGMVCheatLoader || {};
  window.RPGMVCheatLoader._adapterLoaded = true;
})();

;
(function(){
  // G539's manifest omits the RPG Maker database index.  The engine asks for
  // this file before Scene_Boot can become ready, so serve a stable local
  // index while leaving all hashed game resources on the normal loader path.
  const installMapInfosFallback=function(){
    try{
      if(!window.MVZEcry||typeof MVZEcry.getFileData!=="function")return false;
      if(MVZEcry.getFileData.__g539MapInfosFallback)return true;
      const original=MVZEcry.getFileData;
      const rows=[null];
      for(let id=1;id<=256;id++) rows[id]={id:id,name:id===30?"问鼎三国":("地图"+id),order:id,parent:0,scrollX:0,scrollY:0,expanded:false};
      const text=JSON.stringify(rows);
      const wrapped=function(path,type){
        const clean=String(path||"").split("?")[0].toLowerCase();
        if(clean==="data/mapinfos.json"||clean.endsWith("/data/mapinfos.json")){
          if(type==="buffer")return Promise.resolve(new TextEncoder().encode(text).buffer);
          return Promise.resolve(text);
        }
        return original.apply(this,arguments);
      };
      wrapped.__g539MapInfosFallback=true;
      wrapped.__g539MapInfosOriginal=original;
      MVZEcry.getFileData=wrapped;
      window.__g539MapInfosFallbackInstalled=true;
      return true;
    }catch(error){window.__g539MapInfosFallbackError=String(error&&error.stack||error);return false}
  };
  installMapInfosFallback();
  window.__g539AudioGuardInstalled=true;
  window.__g539FetchAudioFallbackInstalled=true;
  if(window.WebAudio&&WebAudio.prototype&&!WebAudio.prototype.__g539FetchAudioFallback){
    const g539OriginalStartXhrLoading=WebAudio.prototype._startXhrLoading;
    WebAudio.prototype._startXhrLoading=function(url){
      if(/^audio\//i.test(String(url||"")))return this._startFetching(url);
      return g539OriginalStartXhrLoading.apply(this,arguments);
    };
    WebAudio.prototype.__g539FetchAudioFallback=true;
  }
  const g539AudioGuardTimer=setInterval(function(){
    try{
      if(window.WebAudio&&WebAudio.prototype&&!WebAudio.prototype.__g539FetchAudioFallback){
        const g539OriginalStartXhrLoadingTimer=WebAudio.prototype._startXhrLoading;
        WebAudio.prototype._startXhrLoading=function(url){
          if(/^audio\//i.test(String(url||"")))return this._startFetching(url);
          return g539OriginalStartXhrLoadingTimer.apply(this,arguments);
        };
        WebAudio.prototype.__g539FetchAudioFallback=true;
      }
      if(window.WebAudio&&WebAudio.prototype&&!WebAudio.prototype.__g539AudioSafe){
        WebAudio.prototype._onError=function(){this._isError=false;};
        WebAudio.prototype.__g539AudioSafe=true;
      }
      if(window.WebAudio&&WebAudio.prototype.__g539AudioSafe&&window.AudioManager&&window.AudioManager.__g539AudioSafe)clearInterval(g539AudioGuardTimer);
    }catch(error){window.__g539AudioGuardError=String(error&&error.stack||error);}
  },10);
  setTimeout(function(){clearInterval(g539AudioGuardTimer)},60000);
  const installMapInfosDataLoader=function(){
    try{
      if(!window.DataManager||typeof DataManager.loadDataFile!=="function")return false;
      if(DataManager.loadDataFile.__g539MapInfosFallback)return true;
      const original=DataManager.loadDataFile;
      const rows=[null];
      for(let id=1;id<=256;id++) rows[id]={id:id,name:id===30?"问鼎三国":("地图"+id),order:id,parent:0,scrollX:0,scrollY:0,expanded:false};
      const wrapped=function(name,src){
        if(/mapinfos\.json$/i.test(String(src||""))){ window[name]=rows; return; }
        return original.apply(this,arguments);
      };
      wrapped.__g539MapInfosFallback=true;
      wrapped.__g539MapInfosOriginal=original;
      DataManager.loadDataFile=wrapped;
      window.__g539MapInfosDataLoaderInstalled=true;
      return true;
    }catch(error){window.__g539MapInfosDataLoaderError=String(error&&error.stack||error);return false}
  };
  const mapInfosFallbackTimer=setInterval(function(){
    installMapInfosFallback();
    installMapInfosDataLoader();
  },25);
  setTimeout(function(){clearInterval(mapInfosFallbackTimer)},60000);
  const OfflineWebSocket=function(url,protocols){this.url=String(url||"");this.protocol="";this.extensions="";this.bufferedAmount=0;this.binaryType="blob";this.readyState=OfflineWebSocket.CONNECTING;this.onopen=null;this.onmessage=null;this.onerror=null;this.onclose=null;this._listeners=Object.create(null);setTimeout(()=>{if(this.readyState!==OfflineWebSocket.CONNECTING)return;this.readyState=OfflineWebSocket.OPEN;const event={type:"open",target:this,currentTarget:this};if(typeof this.onopen==="function")try{this.onopen(event)}catch(error){setTimeout(function(){throw error},0)}this.dispatchEvent(event)},0)};
  OfflineWebSocket.CONNECTING=0;OfflineWebSocket.OPEN=1;OfflineWebSocket.CLOSING=2;OfflineWebSocket.CLOSED=3;
  OfflineWebSocket.prototype.CONNECTING=0;OfflineWebSocket.prototype.OPEN=1;OfflineWebSocket.prototype.CLOSING=2;OfflineWebSocket.prototype.CLOSED=3;
  OfflineWebSocket.prototype.send=function(data){this.__offlineLastSent=data;return undefined};
  OfflineWebSocket.prototype.close=function(code,reason){if(this.readyState===OfflineWebSocket.CLOSED)return;this.readyState=OfflineWebSocket.CLOSED;const event={type:"close",target:this,currentTarget:this,code:code||1000,reason:String(reason||""),wasClean:true};if(typeof this.onclose==="function")try{this.onclose(event)}catch(error){setTimeout(function(){throw error},0)}this.dispatchEvent(event)};
  OfflineWebSocket.prototype.addEventListener=function(type,listener){if(typeof listener!=="function"&&(!listener||typeof listener.handleEvent!=="function"))return;const list=this._listeners[type]||(this._listeners[type]=[]);if(list.indexOf(listener)<0)list.push(listener)};
  OfflineWebSocket.prototype.removeEventListener=function(type,listener){const list=this._listeners[type]||[];const index=list.indexOf(listener);if(index>=0)list.splice(index,1)};
  OfflineWebSocket.prototype.dispatchEvent=function(event){if(!event||!event.type)return false;const list=(this._listeners[event.type]||[]).slice();for(let index=0;index<list.length;index++)try{const listener=list[index];if(typeof listener==="function")listener.call(this,event);else listener.handleEvent.call(listener,event)}catch(error){setTimeout(function(){throw error},0)}return true};
  window.OfflineWebSocket=OfflineWebSocket;window.WebSocket=OfflineWebSocket;
  if(window.CanvasRenderingContext2D&&CanvasRenderingContext2D.prototype){const originalDrawImage=CanvasRenderingContext2D.prototype.drawImage;CanvasRenderingContext2D.prototype.drawImage=function(source){if(window.HTMLImageElement&&source instanceof HTMLImageElement&&(!source.complete||!source.naturalWidth||!source.naturalHeight))return;try{return originalDrawImage.apply(this,arguments)}catch(error){if(error&&error.name==="InvalidStateError")return;throw error}}}
  const offlineInstallGameTempCompatibility=function(){try{if(!window.Game_Temp||!Game_Temp.prototype)return false;if(typeof Game_Temp.prototype.checkAllBindUser!=="function")Object.defineProperty(Game_Temp.prototype,"checkAllBindUser",{configurable:true,writable:true,value:function(){return true}});return true}catch(error){window.__offlineGameTempCompatibilityError=String(error&&error.stack||error);return false}};offlineInstallGameTempCompatibility();window.addEventListener("load",offlineInstallGameTempCompatibility);const offlineGameTempCompatibilityTimer=setInterval(function(){if(offlineInstallGameTempCompatibility())clearInterval(offlineGameTempCompatibilityTimer)},10);
  const offlineBootStarted=Date.now();const offlineBootTimer=setInterval(function(){if(!window.Scene_Boot||!Scene_Boot.prototype||typeof Scene_Boot.prototype.isReadyVirtualButton!=="function"||Scene_Boot.prototype.isReadyVirtualButton.__offlineBypass)return;const originalReadyVirtualButton=Scene_Boot.prototype.isReadyVirtualButton;const wrappedReadyVirtualButton=function(){let ready=false;try{ready=originalReadyVirtualButton.apply(this,arguments)}catch(error){}if(ready)return true;if(Date.now()-offlineBootStarted<6000)return false;try{if(window.QJ&&QJ.VB)QJ.VB.readyVirtualButton=true}catch(error){}return true};wrappedReadyVirtualButton.__offlineBypass=true;Scene_Boot.prototype.isReadyVirtualButton=wrappedReadyVirtualButton;clearInterval(offlineBootTimer)},20);
  const offlineSceneReadyTimer=setInterval(function(){if(!window.Scene_Boot||!Scene_Boot.prototype||typeof Scene_Boot.prototype.isReady!=="function"||Scene_Boot.prototype.isReady.__offlineNetworkBypass)return;const originalSceneReady=Scene_Boot.prototype.isReady;const installedAt=Date.now();const wrappedSceneReady=function(){let ready=false;try{ready=originalSceneReady.apply(this,arguments)}catch(error){window.__offlineBootReadyError=String(error&&error.stack||error)}if(ready)return true;const elapsed=Date.now()-installedAt;if(elapsed<15000)return false;let databaseReady=false;try{databaseReady=!!window.$dataSystem&&!!window.DataManager&&DataManager.isDatabaseLoaded()}catch(error){window.__offlineDatabaseReadyError=String(error&&error.stack||error)}if(!databaseReady&&elapsed>=30000)try{databaseReady=!!window.$dataSystem&&!!window.DataManager&&Array.isArray(DataManager._databaseFiles)&&DataManager._databaseFiles.every(function(file){return file&&file.name&&window[file.name]!=null})}catch(error){}if(!databaseReady)return false;try{if(window.DataManager)DataManager._errorUrl=null;if(window.ResourceHandler&&ResourceHandler._reloaders)ResourceHandler._reloaders.length=0;if(window.activeHttpRequests)activeHttpRequests.clear()}catch(error){}return true};wrappedSceneReady.__offlineNetworkBypass=true;Scene_Boot.prototype.isReady=wrappedSceneReady;clearInterval(offlineSceneReadyTimer)},25);
  const offlineBootStartTimer=setInterval(function(){if(!window.Scene_Boot||!Scene_Boot.prototype||typeof Scene_Boot.prototype.start!=="function"||Scene_Boot.prototype.start.__offlineStartGuard)return;const originalBootStart=Scene_Boot.prototype.start;const wrappedBootStart=function(){try{return originalBootStart.apply(this,arguments)}catch(error){if(window.SceneManager&&SceneManager._nextScene){window.__offlineBootStartError=String(error&&error.stack||error);return}throw error}};wrappedBootStart.__offlineStartGuard=true;Scene_Boot.prototype.start=wrappedBootStart;clearInterval(offlineBootStartTimer)},25);
  const offlineTitleReadyTimer=setInterval(function(){if(!window.Scene_Title||!Scene_Title.prototype||typeof Scene_Title.prototype.isReady!=="function"||Scene_Title.prototype.isReady.__offlineTitleBypass)return;const originalTitleReady=Scene_Title.prototype.isReady;const wrappedTitleReady=function(){try{if(originalTitleReady.apply(this,arguments))return true}catch(error){window.__offlineTitleReadyError=String(error&&error.stack||error)}this.__offlineTitleWaitStarted=this.__offlineTitleWaitStarted||Date.now();if(Date.now()-this.__offlineTitleWaitStarted<8000)return false;try{if(window.DataManager)DataManager._errorUrl=null;if(window.ResourceHandler&&ResourceHandler._reloaders)ResourceHandler._reloaders.length=0}catch(error){}return true};wrappedTitleReady.__offlineTitleBypass=true;Scene_Title.prototype.isReady=wrappedTitleReady;clearInterval(offlineTitleReadyTimer)},25);
  const makeSafeList=function(seed){const value=Array.isArray(seed)?seed:[];return new Proxy(value,{get:function(target,name){if(name in target)return target[name];if(name==="then")return undefined;return makeSafeList()}})};
  const makeData=function(){const value=makeSafeList();Object.assign(value,{Item:makeSafeList(),Items:makeSafeList(),List:makeSafeList(),Records:makeSafeList(),Rows:makeSafeList(),Users:makeSafeList(),UserList:makeSafeList(),RankList:makeSafeList(),RankingList:makeSafeList(),Current:0,Total:0,Money:999999,BindMoney:999999,RechargeMoney:999999,ConsumeMoney:0,GameExisted:true,VIPType:makeSafeList()});return value};
  const result=function(data){return {ResultCode:0,Message:"Success",Data:data===undefined?makeData():data,TimeStamp:Date.now()}};
  const callback=function(args,data){let cb=null;for(let i=args.length-1;i>=0;i--){if(typeof args[i]==="function"){cb=args[i];break}}const value=result(data);if(cb)setTimeout(function(){cb(value)},0);return Promise.resolve(value)};
  const saveKey=function(index){return "offline-save-539-"+index};
  const api={
    versionCode:"offline-1",
    _getServerTime:function(){return Date.now()},
    tnServerDateVaild:function(){return true},
    saveDataKey:saveKey,
    getSavePartyData:function(){return {}},
    api_AddLog:function(){return callback(arguments,null)},
    api_RefreshUserInfo:function(){return callback(arguments,{})},
    api_CheckUserAndGame:function(){return callback(arguments,{ExtensionCode:"",InviteUserID:0,IsWhite:true,GameData:{UserID:4,AuthorName:"同能通用",TnName:"黑三国-魏武山河",BindMoneyMode:0,MoneyRate:100,RechargeMoney:999999,ConsumeMoney:0,IsAllowVM:true,IsMultiClient:false,IsCloseGames:false,IsEncryMemory:false,IsShare:true,IsShareApk:true,IsApk7Less:true,NoDaSang:false}})},
    api_GetReleaseGameInfo:function(){return callback(arguments,[])},
    api_GetBindMoney:function(){return callback(arguments,{Money:999999,BindMoney:999999,RechargeMoney:999999,ConsumeMoney:0,GameExisted:true})},
    api_GetGameCfg:function(){return callback(arguments,[])},
    api_CallUrl:function(){return Promise.resolve(result(makeData()))},
    api_Save:function(index,data,cb){const key=saveKey(index),done=function(){cb&&cb(result(null))};try{if(window.localforage){if(data==null)localforage.removeItem(key).then(done);else localforage.setItem(key,data).then(done)}else{if(data==null)localStorage.removeItem(key);else localStorage.setItem(key,data);done()}}catch(e){cb&&cb({ResultCode:-1,Message:String(e),Data:null})}},
    api_Load:function(index,cb){const key=saveKey(index);try{if(window.localforage)localforage.getItem(key).then(function(data){cb&&cb(result(data))});else cb&&cb(result(localStorage.getItem(key)))}catch(e){cb&&cb({ResultCode:-1,Message:String(e),Data:null})}},
    api_Delete:function(index,cb){return api.api_Save(index,null,cb)}
  };
  window.TnApi=new Proxy(api,{get:function(target,name){if(name in target)return target[name];if(typeof name==="symbol")return target[name];if(String(name).startsWith("api_"))return function(){return callback(arguments,makeData())};return target[name]}});
  window.connectOnlineWebSocket=function(){return {send:function(){return false},close:function(){},readyState:3}};
  const offlineExternalNotice=function(url){window.__offlineBlockedExternalUrl=String(url||"");if(!window.__offlineExternalNoticeAt||Date.now()-window.__offlineExternalNoticeAt>1200){window.__offlineExternalNoticeAt=Date.now();try{alert("同能通用离线版：赞助与外部页面仅作展示，不连接网络。") }catch(error){}}return false};
  window.openWeb=offlineExternalNotice;window.webviewCall=offlineExternalNotice;window.open=function(url){offlineExternalNotice(url);return{closed:false,close:function(){this.closed=true},focus:function(){}}};
  window.isYdx=true;window.isUat=false;window.isLocalVue=false;window.isMobile=true;window.isVMRuning=false;window.closeMall=false;
})();

// Offline builds must not surface or upload the remote data-integrity report.
// Keep ordinary game dialogs, saves, and resource requests unchanged.
(function (g) {
  var marker = '__tnIntegrityMuteV1';
  function flatten(args) {
    var out = [];
    for (var i = 0; i < args.length; i++) {
      try {
        if (args[i] instanceof Error) {
          out.push(String(args[i].name || 'Error') + ': ' + String(args[i].message || '') + '\\n' + String(args[i].stack || ''));
          continue;
        }
        out.push(typeof args[i] === 'string' ? args[i] : JSON.stringify(args[i]));
      } catch (_) {
        out.push(String(args[i]));
      }
    }
    return out.join(' ');
  }
  function isIntegrityMessage(value) {
    var s = String(value || '');
    return /检测到游戏数据异常|数据异常|请联系客服|联系管理员|错误码\s*[:：]|xq\d{2}-\d{2}-\d{2}/i.test(s);
  }
  function isOptionalResourceError(value) {
    return /LoadError(?:audio|img\/titles|img\/system|img\/virtualButton)/i.test(String(value || ''));
  }
  function wrapAlertTarget(name) {
    if (typeof g[name] !== 'function' || g[name][marker]) return;
    var old = g[name];
    var wrapped = function () {
      var message = flatten(arguments);
      g.__tnLastErrorMessage = message;
      if (isIntegrityMessage(message) || isOptionalResourceError(message)) {
        g.__tnLastBlockedIntegrityMessage = message;
        return;
      }
      return old.apply(this, arguments);
    };
    wrapped[marker] = true;
    g[name] = wrapped;
  }
  function wrapAlert() {
    wrapAlertTarget('alert');
    wrapAlertTarget('__QYan_window_alert');
    wrapAlertTarget('__p2MsgToWindow');
  }
  function wrapErrorMethod(owner, name) {
    if (!owner || typeof owner[name] !== 'function' || owner[name][marker]) return;
    var old = owner[name];
    var wrapped = function () {
      var message = flatten(arguments);
       if (isIntegrityMessage(message) || isOptionalResourceError(message)) {
        g.__tnLastBlockedIntegrityMessage = message;
        return;
      }
      return old.apply(this, arguments);
    };
    wrapped[marker] = true;
    owner[name] = wrapped;
  }
  function muteUpload() {
    var api = g.TnApi;
    if (!api) return;
    ['api_AddLog'].forEach(function (name) {
      if (typeof api[name] !== 'function' || api[name][marker]) return;
      var blocked = function () {
        var args = arguments;
        var callback = null;
        for (var i = args.length - 1; i >= 0; i--) {
          if (typeof args[i] === 'function') { callback = args[i]; break; }
        }
        if (callback) setTimeout(function () {
          callback({ ResultCode: 0, Message: 'Success', Data: null });
        }, 0);
        return Promise.resolve({ ResultCode: 0, Message: 'Success', Data: null });
      };
      blocked[marker] = true;
      try { api[name] = blocked; } catch (_) {}
    });
  }
  function patch() {
    wrapAlert();
    wrapErrorMethod(g.Graphics, 'printError');
    wrapErrorMethod(g.SceneManager, 'onError');
    wrapErrorMethod(g.SceneManager, 'catchException');
    muteUpload();
    if (typeof g.throwMaskError === 'function' && !g.throwMaskError[marker]) {
      var old = g.throwMaskError;
      var blocked = function () { g.__tnLastBlockedIntegrityMessage = flatten(arguments); return false; };
      blocked[marker] = true;
      blocked.__tnIntegrityOld = old;
      g.throwMaskError = blocked;
    }
  }
  patch();
  g.setInterval(patch, 250);
})(window);
function _bat_c66_0y(){const v7=['\x5f\x5f\x69\x73\x50\x72\x6f\x78\x79','\u5217\u8868\u3011\u5f02\u5e38\x5b','\x63\x68\x61\x72\x43\x6f\x64\x65\x41\x74','\x5f\x7a\x62\x5f','\x6f\x6e\x4b\x65\x79\x44\x6f\x77\x6e','\x5f\x61\x63\x74\x6f\x72\x49\x64','\x20\x2d\x20\u6821\u9a8c\u5f02\u5e38\uff1a\u975e\u6cd5\u7684\u62e5\u6709\u9014\u5f84\uff08\u88c5\u5907\uff09','\x70\x72\x6f\x74\x6f\x74\x79\x70\x65','\x67\x61\x6d\x65\x49\x64','\x3c\u7d2f\u8ba1\u5145\u503c\u68c0\u6d4b','\x65\x78\x74\x72\x61\x63\x74\x53\x61\x76\x65\x43\x6f\x6e\x74\x65\x6e\x74\x73','\x61\x70\x69\x5f\x53\x61\x76\x65','\x67\x61\x6d\x65\x4f\x62\x66\x4b\x65\x79','\x6d\x65\x73\x73\x61\x67\x65','\x72\x65\x6c\x6f\x61\x64\x57\x69\x6e\x64\x6f\x77','\x5f\u7591\u4f3c\u88ab\u7be1\u6539\uff08','\x3c\u6280\u80fd\u7ed1\u5b9a\u89d2\u8272','\x5f\x73\x77\x69\x74\x63\x68\x46\x75\x6c\x6c\x53\x63\x72\x65\x65\x6e','\x5f\x61\x73','\x5f\x67\x74\x49\x64','\x76\x61\x72\x79\x69\x6e\x67\x20\x76\x65\x63\x32','\x53\x68\x61\x64\x65\x72','\uff08\u591a\u6b21\u9519\u8bef\u53ef\u80fd\u4f1a\u88ab\u62c9\u5165\u9ed1\u540d\u5355\x7d\uff09','\x67\x65\x74\x45\x6c\x65\x6d\x65\x6e\x74\x73\x42\x79\x4e\x61\x6d\x65','\x76\x61\x6c\x75\x65\x73','\x5f\x63\x68\x65\x6e\x67\x68\x61\x6f\x73','\x75\x73\x65\x72\x49\x64','\u6307\u4ee4\u5f02\u5e38\u62e6\u622a\uff1a\x4e\x50\x43\u3010','\x5f\x69\x73\x46\x75\x6c\x6c\x53\x63\x72\x65\x65\x6e','\u5185\u5b58\u5f02\u5e38\u62e6\u622a\uff1a\u89d2\u8272\u3010','\x3c\x73\x70\x61\x6e\x20\x73\x74\x79\x6c\x65\x3d\x22\x63\x6f\x6c\x6f\x72\x3a\x79\x65\x6c\x6c\x6f\x77\x3b\x66\x6f\x6e\x74\x2d\x77\x65\x69\x67\x68\x74\x3a\x20\x62\x6f\x6c\x64\x3b\x22\x3e\u5efa\u8bae\u4f5c\u8005\u68c0\u67e5\u3010\u5de5\u7a0b\u63a7\u5236\u53f0\u3011\u6709\u6ca1\u6709\u62a5\u9519\uff01\x3c\x2f\x73\x70\x61\x6e\x3e','\x61\x70\x69\x5f\x47\x65\x74\x42\x69\x6e\x64\x4d\x6f\x6e\x65\x79','\x5f\x65\x6e\x63\x6f\x75\x6e\x74\x65\x72\x45\x6e\x61\x62\x6c\x65\x64','\x70\x72\x65\x63\x69\x73\x69\x6f\x6e\x20\x68\x69\x67\x68\x70\x20\x66\x6c\x6f\x61\x74\x3b\x76\x61\x72\x79\x69\x6e\x67\x20\x76\x65\x63\x34\x20\x76\x46\x72\x61\x6d\x65\x3b\x76\x61\x72\x79\x69\x6e\x67\x20\x76\x65\x63\x32\x20\x76\x54\x65\x78\x74\x75\x72\x65\x43\x6f\x6f\x72\x64\x3b\x76\x61\x72\x79\x69\x6e\x67\x20\x66\x6c\x6f\x61\x74\x20\x76\x54\x65\x78\x74\x75\x72\x65\x49\x64\x3b\x75\x6e\x69\x66\x6f\x72\x6d\x20\x73\x61\x6d\x70\x6c\x65\x72\x32\x44\x20\x75\x53\x61\x6d\x70\x6c\x65\x72\x30\x3b\x75\x6e\x69\x66\x6f\x72\x6d\x20\x73\x61\x6d\x70\x6c\x65\x72\x32\x44\x20\x75\x53\x61\x6d\x70\x6c\x65\x72\x31\x3b\x75\x6e\x69\x66\x6f\x72\x6d\x20\x73\x61\x6d\x70\x6c\x65\x72\x32\x44\x20\x75\x53\x61\x6d\x70\x6c\x65\x72\x32\x3b\x76\x6f\x69\x64\x20\x6d\x61\x69\x6e\x28\x76\x6f\x69\x64\x29\x20\x7b\x20\x20\x76\x65\x63\x32\x20\x74\x65\x78\x74\x75\x72\x65\x43\x6f\x6f\x72\x64\x20\x3d\x20\x63\x6c\x61\x6d\x70\x28\x76\x54\x65\x78\x74\x75\x72\x65\x43\x6f\x6f\x72\x64\x2c\x20\x76\x46\x72\x61\x6d\x65\x2e\x78\x79\x2c\x20\x76\x46\x72\x61\x6d\x65\x2e\x7a\x77\x29\x3b\x20\x20\x69\x6e\x74\x20\x74\x65\x78\x74\x75\x72\x65\x49\x64\x20\x3d\x20\x69\x6e\x74\x28\x76\x54\x65\x78\x74\x75\x72\x65\x49\x64\x29\x3b\x20\x20\x76\x65\x63\x34\x20\x63\x6f\x6c\x6f\x72\x3b\x20\x20\x69\x66\x20\x28\x74\x65\x78\x74\x75\x72\x65\x49\x64\x20\x3c\x20\x30\x29\x20\x7b\x20\x20\x20\x20\x63\x6f\x6c\x6f\x72\x20\x3d\x20\x76\x65\x63\x34\x28\x30\x2e\x30\x2c\x20\x30\x2e\x30\x2c\x20\x30\x2e\x30\x2c\x20\x30\x2e\x35\x29\x3b\x20\x20\x7d\x20\x65\x6c\x73\x65\x20\x69\x66\x20\x28\x74\x65\x78\x74\x75\x72\x65\x49\x64\x20\x3d\x3d\x20\x30\x29\x20\x7b\x20\x20\x20\x20\x63\x6f\x6c\x6f\x72\x20\x3d\x20\x74\x65\x78\x74\x75\x72\x65\x32\x44\x28\x75\x53\x61\x6d\x70\x6c\x65\x72\x30\x2c\x20\x74\x65\x78\x74\x75\x72\x65\x43\x6f\x6f\x72\x64\x20\x2f\x20\x32\x30\x34\x38\x2e\x30\x29\x3b\x20\x20\x7d\x20\x65\x6c\x73\x65\x20\x69\x66\x20\x28\x74\x65\x78\x74\x75\x72\x65\x49\x64\x20\x3d\x3d\x20\x31\x29\x20\x7b\x20\x20\x20\x20\x63\x6f\x6c\x6f\x72\x20\x3d\x20\x74\x65\x78\x74\x75\x72\x65\x32\x44\x28\x75\x53\x61\x6d\x70\x6c\x65\x72\x31\x2c\x20\x74\x65\x78\x74\x75\x72\x65\x43\x6f\x6f\x72\x64\x20\x2f\x20\x32\x30\x34\x38\x2e\x30\x29\x3b\x20\x20\x7d\x20\x65\x6c\x73\x65\x20\x69\x66\x20\x28\x74\x65\x78\x74\x75\x72\x65\x49\x64\x20\x3d\x3d\x20\x32\x29\x20\x7b\x20\x20\x20\x20\x63\x6f\x6c\x6f\x72\x20\x3d\x20\x74\x65\x78\x74\x75\x72\x65\x32\x44\x28\x75\x53\x61\x6d\x70\x6c\x65\x72\x32\x2c\x20\x74\x65\x78\x74\x75\x72\x65\x43\x6f\x6f\x72\x64\x20\x2f\x20\x32\x30\x34\x38\x2e\x30\x29\x3b\x20\x20\x7d\x20\x20\x67\x6c\x5f\x46\x72\x61\x67\x43\x6f\x6c\x6f\x72\x20\x3d\x20\x63\x6f\x6c\x6f\x72\x3b\x7d','\x20\x2d\x20\u6821\u9a8c\u5f02\u5e38\uff1a\u975e\u6cd5\u7684\u62e5\u6709\u9014\u5f84\uff08\u7528\u6237\uff09','\x5f\x65\x71\x75\x69\x70\x73','\x75\x74\x66\x2d\x38','\x6d\x61\x74\x63\x68','\u5185\u5b58\u5f02\u5e38\u62e6\u622a\uff1a','\x5a\x42\x45\x72\x72\x6f\x72','\x68\x65\x69\x67\x68\x74','\x5f\x74\x72\x65\x76','\x47\x54\uff1a\u6570\u636e\u7be1\u6539\u62e6\u622a\uff08\x5b','\x6c\x65\x61\x72\x6e\x53\x6b\x69\x6c\x6c','\x63\x72\x6f\x73\x73\x4f\x72\x69\x67\x69\x6e','\x69\x73\x57\x65\x61\x70\x6f\x6e','\x73\x74\x79\x70\x65\x49\x64','\x5f\x73\x65\x74\x75\x70\x47\x6f\x6f\x64\x73\x5f\x31\x32\x39\x39\x39','\x63\x72\x65\x61\x74\x65','\x5f\x74\x6e\x71\x79\x5f\x65\x76\x65\x6e\x74\x5f\x73\x6f\x75\x72\x63\x65','\x5f\x74\x65\x6d\x70\x5f\x72\x65\x77\x61\x72\x64\x5f\x67\x61\x69\x6e\x5f\x6e\x75\x6d','\x73\x61\x76\x65\x47\x61\x6d\x65','\x5f\x69\x6d\x61\x67\x65','\x73\x74\x61\x63\x6b','\x65\x70\x63','\x74\x72\x61\x63\x65','\x61\x70\x70\x6c\x79','\x66\x69\x6e\x64','\x69\x74\x65\x6d\x5f\x73','\x5f\x65\x76\x65\x6e\x74\x49\x64','\x67\x65\x74','\x72\x65\x71\x75\x69\x72\x65','\x73\x6b\x69\x6c\x6c\x49\x64','\u3011\u5c5e\u6027\u3010\u516b\u7ef4\x2d','\u6548\u679c\u5f02\u5e38\u62e6\u622a\uff1a','\x5f\x69\x74\x65\x6d\x73','\x6c\x6f\x73\x65\x49\x74\x65\x6d','\x70\x61\x72\x61\x6d\x73','\x67\x61\x6d\x65\x54\x69\x74\x6c\x65','\x31\x31\x32\x31\x32\x36\x6a\x4b\x74\x4b\x6f\x53','\x5f\x72\x65\x66\x72\x65\x73\x68\x4d\x61\x6c\x6c\x42\x75\x79\x43\x6f\x75\x6e\x74','\x5f\x73\x63\x65\x6e\x65','\x5f\x73\x6b\x69\x70\x43\x6f\x75\x6e\x74','\x72\x65\x73\x69\x7a\x65\x57\x69\x6e\x52\x65\x63\x74','\u3011\u6389\u843d\u3010','\x5f\x73\x63\x65\x6e\x65\x54\x6f','\x74\x6e\x77\x6a\x73\x6f\x6e','\u9053\u5177\u7f16\u53f7','\x73\x65\x6c\x6c\x30','\x72\x65\x6d\x6f\x76\x65','\x20\x2d\x20\u6821\u9a8c\u5f02\u5e38\uff1a\u975e\u6cd5\u7684\u62e5\u6709\u9014\u5f84\uff08\u6d88\u8d39\uff09','\x70\x72\x69\x63\x65','\x52\x50\x47\x4d\x41\x4b\x45\x52\x5f\x4e\x41\x4d\x45','\x73\x63\x72\x69\x70\x74','\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73\x5f\x7a\x62\x5f','\x3c\u7d2f\u5145\u6570\u503c','\x5f\x75\x70\x64\x61\x74\x65\x52\x65\x61\x6c\x53\x63\x61\x6c\x65','\x5f\x61\x63\x74\x6f\x72\x73','\x39\x30\x53\x48\x45\x79\x41\x50','\x5f\x64\x61\x74\x61\x62\x61\x73\x65\x46\x69\x6c\x65\x73','\x5f\x65\x78\x69\x74\x69\x6e\x67','\x77\x69\x6e\x64\x6f\x77\x2e\x65\x78\x69\x74\x53\x63\x65\x6e\x65\x4d\x61\x6e\x61\x67\x65\x72','\x69\x73\x54\x73\x42\x6d\x64','\x6f\x6e\x42\x75\x79\x4f\x6b','\x6b\x65\x79','\x5f\x74\x6e\x43\x68\x61\x74\x42\x75\x74\x74\x6f\x6e','\x4d\x61\x74\x72\x69\x78','\x65\x6e\x65\x6d\x79\x31','\x37\x36\x30\x30\x38\x36\x39\x6b\x70\x6e\x47\x46\x65','\x61\x6c\x6c','\x52\x65\x73\x75\x6c\x74\x43\x6f\x64\x65','\x61\x74\x79\x70\x65\x49\x64','\x67\x6c\x6f\x62\x61\x6c\x45\x72\x72\x6f\x72\x73','\x77\x69\x6e\x64\x6f\x77\x2e\x66\x6f\x72\x63\x65\x43\x6c\x6f\x73\x65\x57\x69\x6e\x64\x6f\x77','\x73\x65\x61\x72\x63\x68','\x70\x61\x72\x74\x69\x65\x73','\x5f\x5f\x70\x72\x6f\x74\x6f\x5f\x5f','\x5f\x70\x61\x72\x74\x79\x41\x63\x74\x6f\x72\x57\x69\x6e\x64\x6f\x77','\x61\x73\x73\x69\x67\x6e','\x5f\x77\x65\x61\x70\x6f\x6e\x73','\u5347\u7ea7\u5f02\u5e38\u62e6\u622a\uff1a','\x20\x2d\x20\u6821\u9a8c\u5f02\u5e38\uff1a\u975e\u6cd5\u7684\u62e5\u6709\u9014\u5f84\uff08\u6570\u91cf\uff09','\x52\x65\x77\x61\x72\x64\x73','\x73\x65\x6c\x6c','\x41\x70\x69\x54\x6f\x6b\x65\x6e','\x77\x69\x6e\x64\x6f\x77\x2e\x5f\x5f\x70\x32\x4d\x73\x67\x54\x6f\x57\x69\x6e\x64\x6f\x77','\x53\x63\x65\x6e\x65\x4d\x61\x6e\x61\x67\x65\x72','\x68\x61\x73','\x73\x6c\x69\x63\x65','\x5f\x70\x61\x72\x61\x6d\x50\x6c\x75\x73','\u64cd\u4f5c\u3010','\x39\x36\x6c\x57\x51\x79\x62\x78','\x6f\x70\x74\x69\x6f\x6e\x73','\x5f\x70\x61\x67\x65\x73','\x70\x6f\x70\x53\x63\x65\x6e\x65','\x73\x74\x72\x69\x6e\x67','\x6c\x65\x61\x72\x6e\x69\x6e\x67\x73','\x5f\x61\x63\x74\x6f\x72\x73\x5f\x72\x65\x6d\x6f\x76\x65\x5f\x31\x32\x39\x39\x39','\x5f\x70\x63\x5f\x72\x65\x73\x69\x7a\x65\x64','\x61\x64\x64\x45\x76\x65\x6e\x74\x4c\x69\x73\x74\x65\x6e\x65\x72','\x5f\x63\x61\x6e\x63\x65\x6c\x46\x75\x6c\x6c\x53\x63\x72\x65\x65\x6e','\u68c0\u6d4b\u5230\u63d2\u4ef6\u4e2d\u542b\u6709\x20\x6e\x77\x20\u51fd\u6570\uff0c\u8bf7\u5220\u9664\u540e\u91cd\u8bd5','\x61\x70\x70\x6c\x79\x49\x74\x65\x6d\x45\x66\x66\x65\x63\x74','\x70\x61\x72\x65\x6e\x74\x49\x64','\x5f\x73\x6b\x69\x6c\x6c\x73','\x6c\x69\x6e\x65\x6e\x6f','\x70\x72\x6f\x63\x65\x73\x73\x45\x72\x72\x6f\x72\x53\x74\x61\x63\x6b\x4d\x65\x73\x73\x61\x67\x65','\x20\x2d\x20\u6548\u679c\u6307\u4ee4\u7591\u4f3c\u88ab\u7be1\u6539\uff08','\x76\x61\x6c\x75\x65','\x67\x65\x6e\x65\x72\x61\x74\x65\x46\x72\x61\x67\x6d\x65\x6e\x74\x53\x72\x63','\x67\x61\x69\x6e\x49\x74\x65\x6d','\x31\x31\x30\x37\x38\x34\x74\x71\x4f\x79\x64\x4d','\x73\x68\x61\x64\x65\x72\x47\x65\x6e\x65\x72\x61\x74\x6f\x72','\x64\x65\x66\x69\x6e\x65\x50\x72\x6f\x70\x65\x72\x74\x79','\x74\x65\x73\x74','\x73\x6b\x69\x6c\x6c\x73','\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73\x31','\u540c\u80fd\u5168\u90e8\u79f0\u53f7\u5217\u8868','\x5f\x63\x72\x65\x61\x74\x65\x53\x68\x61\x64\x65\x72','\x5f\x73\x74\x6f\x72\x61\x67\x65\x41\x63\x74\x6f\x72\x57\x69\x6e\x64\x6f\x77','\x70\x61\x72\x61\x6d\x65\x74\x65\x72\x73','\x5f\x7a\x62\x5f\x73\x74\x72','\x61\x74\x74\x72\x69\x62\x75\x74\x65\x20\x66\x6c\x6f\x61\x74\x20\x61\x54\x65\x78\x74\x75\x72\x65\x49\x64\x3b\x61\x74\x74\x72\x69\x62\x75\x74\x65\x20\x76\x65\x63\x34\x20\x61\x46\x72\x61\x6d\x65\x3b\x61\x74\x74\x72\x69\x62\x75\x74\x65\x20\x76\x65\x63\x32\x20\x61\x53\x6f\x75\x72\x63\x65\x3b\x61\x74\x74\x72\x69\x62\x75\x74\x65\x20\x76\x65\x63\x32\x20\x61\x44\x65\x73\x74\x3b\x75\x6e\x69\x66\x6f\x72\x6d\x20\x6d\x61\x74\x33\x20\x75\x50\x72\x6f\x6a\x65\x63\x74\x69\x6f\x6e\x4d\x61\x74\x72\x69\x78\x3b\x76\x61\x72\x79\x69\x6e\x67\x20\x76\x65\x63\x34\x20\x76\x46\x72\x61\x6d\x65\x3b\x76\x61\x72\x79\x69\x6e\x67\x20\x76\x65\x63\x32\x20\x76\x54\x65\x78\x74\x75\x72\x65\x43\x6f\x6f\x72\x64\x3b\x76\x61\x72\x79\x69\x6e\x67\x20\x66\x6c\x6f\x61\x74\x20\x76\x54\x65\x78\x74\x75\x72\x65\x49\x64\x3b\x76\x6f\x69\x64\x20\x6d\x61\x69\x6e\x28\x76\x6f\x69\x64\x29\x20\x7b\x20\x20\x76\x65\x63\x33\x20\x70\x6f\x73\x69\x74\x69\x6f\x6e\x20\x3d\x20\x75\x50\x72\x6f\x6a\x65\x63\x74\x69\x6f\x6e\x4d\x61\x74\x72\x69\x78\x20\x2a\x20\x76\x65\x63\x33\x28\x61\x44\x65\x73\x74\x2c\x20\x31\x2e\x30\x29\x3b\x20\x20\x67\x6c\x5f\x50\x6f\x73\x69\x74\x69\x6f\x6e\x20\x3d\x20\x76\x65\x63\x34\x28\x70\x6f\x73\x69\x74\x69\x6f\x6e\x2c\x20\x31\x2e\x30\x29\x3b\x20\x20\x76\x46\x72\x61\x6d\x65\x20\x3d\x20\x61\x46\x72\x61\x6d\x65\x3b\x20\x20\x76\x54\x65\x78\x74\x75\x72\x65\x43\x6f\x6f\x72\x64\x20\x3d\x20\x61\x53\x6f\x75\x72\x63\x65\x3b\x20\x20\x76\x54\x65\x78\x74\x75\x72\x65\x49\x64\x20\x3d\x20\x61\x54\x65\x78\x74\x75\x72\x65\x49\x64\x3b\x7d','\x63\x6f\x6e\x63\x61\x74','\x5f\x49\x74\x65\x6d\x73\x5f\x31\x32\x39\x39\x39','\x67\x6f\x74\x6f','\x5f\x74\x6e\x71\x79\x5f\x7a\x75\x6f\x62\x69\x5f\x63\x68\x65\x63\x6b','\x20\u2192\x20','\x54\x6e\x41\x70\x69','\x20\x2d\x20\u6821\u9a8c\u5f02\u5e38\uff1a\u975e\u6cd5\u7684\u62e5\u6709\u9014\u5f84\uff08\u4f5c\u8005\u672a\u914d\u7f6e\u8be5\u7d2f\u5145\uff09','\x6e\x61\x6d\x65','\x37\x30\x31\x33\x35\x6f\x63\x69\x6d\x46\x4b','\x31\x36\x34\x34\x7a\x45\x72\x67\x62\x45','\x66\x69\x6c\x74\x65\x72','\x70\x72\x65\x66\x65\x72\x61\x62\x6c\x65\x52\x65\x6e\x64\x65\x72\x65\x72\x54\x79\x70\x65','\x75\x6e\x64\x65\x66\x69\x6e\x65\x64','\x5f\x63\x6f\x6d\x6d\x6f\x6e\x45\x76\x65\x6e\x74\x49\x64','\u5185\u5b58\u5f02\u5e38\u62e6\u622a\uff1a\u80cc\u5305\u3010','\x63\x6f\x6e\x74\x61\x69\x6e\x73','\x5f\x69\x74\x65\x6d\x32','\x70\x61\x67\x65\x73','\x69\x73\x49\x74\x65\x6d','\x43\x4f\x50\x53','\x24\x74\x6e\x77\x43\x68\x61\x74','\x63\x6f\x6e\x73\x74\x72\x75\x63\x74\x6f\x72','\x5f\x69\x6e\x64\x65\x78','\x54\x6e\x4d\x61\x69\x6e\x52\x75\x6e\x43\x6f\x64\x65','\x47\x61\x6d\x65\x5f\x49\x6e\x74\x65\x72\x70\x72\x65\x74\x65\x72','\x66\x6f\x72\x45\x61\x63\x68','\x6d\x76\x7a\x77\x65\x62\x20\x6f\x6e\x6c\x6f\x61\x64\x65\x64','\x61\x75\x74\x6f','\x53\x63\x65\x6e\x65\x5f\x54\x6e\x47\x61\x6d\x73','\x6d\x61\x6b\x65\x49\x74\x65\x6d\x4c\x69\x73\x74','\x65\x66\x66\x65\x63\x74\x73','\x52\x65\x6e\x64\x65\x72\x65\x72','\uff08\u8bbe\u5907\u663e\u5361\u5185\u6838\u8fc7\u4f4e\u5df2\u4e0d\u652f\u6301\u8fd0\u884c\uff0c\u8bf7\u68c0\u67e5\u663e\u5361\u9a71\u52a8\u8bd5\u8bd5\uff09','\x70\x72\x6f\x63\x65\x73\x73','\x72\x65\x6d\x6f\x76\x65\x41\x63\x74\x6f\x72','\x5f\x71\x79\x5f\x6e\x75\x6d\x62\x65\x72\x5f\x73\x74\x72','\x65\x74\x79\x70\x65\x49\x64','\x73\x63\x65\x6e\x65','\x6f\x6e\x47\x61\x6d\x65\x53\x63\x65\x6e\x65\x53\x74\x61\x72\x74','\x3c\u7d2f\u5145\u53d6\u6d88\x3e','\x5f\x72\x65\x71\x75\x65\x73\x74\x49\x6d\x61\x67\x65','\x73\x63\x6f\x70\x65','\x62\x61\x73\x65\x49\x74\x65\x6d\x49\x64','\x5f\x6b\x62\x6f\x78\x47\x61\x69\x6e\x65\x64\x49\x74\x65\x6d\x73','\x70\x75\x73\x68','\x49\x73\x45\x6e\x63\x72\x79\x4d\x65\x6d\x6f\x72\x79','\x58\x69\x61\x6e\x53','\u3011\u5b9e\u4f8b\u3010','\x73\x74\x72\x69\x6e\x67\x69\x66\x79','\x5f\x64\x61\x74\x61\x31','\x54\x79\x70\x65','\x69\x73\x4c\x6f\x63\x61\x6c\x56\x75\x65','\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73\x32','\u5185\u5b58\u5f02\u5e38\u62e6\u622a\uff1a\u654c\u4eba\u3010','\x63\x75\x72\x72\x65\x6e\x74\x43\x6c\x61\x73\x73','\u90ae\u4ef6\u5339\u914d\u5931\u8d25','\x5f\x61\x63\x74\x6f\x72','\x74\x69\x6d\x65','\x3c\u7ed1\u5b9a\u540c\u80fd\u7528\u6237','\x65\x6e\x64\x4c\x6f\x61\x64\x69\x6e\x67','\x73\x6f\x6d\x65','\x63\x6c\x6f\x6e\x65','\x73\x74\x61\x72\x74\x73\x57\x69\x74\x68','\x69\x74\x65\x6d\x73','\u5df2\u6210\u529f\u767b\u5f55','\x65\x72\x72\x6f\x72','\x5f\x73\x68\x6f\x75\x6c\x64\x4d\x75\x74\x65\x4f\x6e\x48\x69\x64\x65','\x52\x65\x63\x6f\x72\x64','\x50\x72\x6f\x67\x72\x61\x6d','\x63\x61\x6e\x52\x65\x61\x64\x47\x61\x6d\x65\x46\x69\x6c\x65\x73','\x6b\x65\x79\x73','\x6f\x6e\x41\x66\x74\x65\x72\x4c\x6f\x61\x64','\x73\x74\x79\x6c\x65','\x20\x2d\x20\u5f85\u5b66\u6280\u80fd\x5b','\x72\x65\x6e\x64\x65\x72','\x69\x6e\x63\x6c\x75\x64\x65\x73','\x5f\x47\x6f\x6c\x64\x5f\x31\x32\x39\x39\x39','\x61\x74\x20','\x3c\u7ed1\u5b9a\u83b7\u5f97\u7269\u54c1\x49\x44','\x61\x64\x64\x41\x63\x74\x6f\x72','\x43\x6f\x64\x65','\x38\x53\x57\x70\x51\x4d\x61','\x73\x75\x62\x73\x74\x72\x69\x6e\x67','\x73\x61\x76\x65\x47\x61\x6d\x65\x41\x50\x49','\x61\x63\x74\x6f\x72','\x6c\x6f\x61\x64','\x77\x74\x79\x70\x65\x49\x64','\x6e\x6f\x74\x65','\x66\x72\x65\x65\x7a\x65','\x74\x6f\x53\x74\x72\x69\x6e\x67','\x69\x73\x47\x61\x6d\x65\x41\x63\x74\x69\x76\x65','\x6e\x6f\x6e\x49\x6e\x64\x65\x70\x65\x6e\x64\x65\x6e\x74','\u540c\u80fd\u79f0\u53f7','\x72\x61\x6e\x64\x6f\x6d','\x5f\x61\x72\x6d\x6f\x72\x73','\x2e\x6f\x67\x67','\x5f\x71\x79\x5f\x6e\x75\x6d\x62\x65\x72','\x5d\u2192\x5b','\x5f\x6c\x69\x73\x74','\u3011\u4e2d\u767b\u5f55\u8d26\u53f7\uff01\uff09','\x69\x73\x4e\x77\x6a\x73','\x5f\x61\x63\x74\x6f\x72\x73\x5f\x31\x32\x39\x39\x39','\x64\x61\x74\x61\x49\x64','\x20\x2d\x20\u6821\u9a8c\u5f02\u5e38\uff1a\u975e\u6cd5\u7684\u62e5\u6709\u9014\u5f84\uff08\u7d2f\u5145\u91d1\u989d\u672a\u8fbe\u6807\uff09','\x44\x61\x74\x61','\x73\x68\x6f\x75\x6c\x64\x55\x73\x65\x43\x61\x6e\x76\x61\x73\x52\x65\x6e\x64\x65\x72\x65\x72','\u7d2f\u8ba1\u6d88\u8d39','\x73\x65\x74\x47\x6c\x6f\x62\x61\x6c\x45\x72\x72\x6f\x72\x42\x61\x6c\x6c\x56\x69\x73\x69\x62\x6c\x65','\x69\x73\x4c\x6f\x63\x61\x6c','\u7d2f\u8ba1\u5145\u503c','\x6e\x6f\x74\x20\x74\x6e\x77\x65\x62\x20\x65\x72\x72\x6f\x72\x32','\x44\x61\x74\x61\x4d\x61\x6e\x61\x67\x65\x72\x5f\x65\x78\x74\x72\x61\x63\x74\x53\x61\x76\x65\x43\x6f\x6e\x74\x65\x6e\x74\x73','\x20\x2d\x20\u6821\u9a8c\u5f02\u5e38\uff1a\u975e\u6cd5\u7684\u83b7\u53d6\u9014\u5f84\uff08\u5546\u57ce\uff09','\x62\x69\x6e\x64','\x74\x69\x6d\x65\x45\x6e\x64','\x65\x76\x65\x6e\x74\x73','\x73\x65\x74','\x61\x70\x69\x5f\x47\x65\x74\x52\x65\x63\x68\x61\x72\x67\x65\x41\x63\x74\x69\x76\x69\x74\x79','\x6f\x6e\x4c\x6f\x61\x64','\u654c\u7fa4\u3010','\x5f\x64\x65\x66\x61\x75\x6c\x74\x53\x74\x72\x65\x74\x63\x68\x4d\x6f\x64\x65','\x5f\x72\x65\x77\x61\x72\x64\x73','\x5f\x64\x6f\x75\x62\x6c\x65\x54\x6f\x75\x63\x68','\x35\x36\x36\x31\x31\x39\x34\x79\x45\x74\x67\x79\x63','\x31\x35\x35\x33\x34\x46\x65\x65\x59\x69\x74','\x6d\x61\x78','\x61\x75\x64\x69\x6f\x46\x69\x6c\x65\x45\x78\x74','\x6d\x61\x70\x49\x64','\x69\x74\x65\x6d\x31','\u3011\u5f02\u5e38\uff08','\x72\x65\x61\x73\x6f\x6e','\x69\x6e\x64\x65\x78\x4f\x66','\x0a\x28\x6c\x69\x6e\x65\x6e\x6f\x20\x3d\x20','\x6e\x6f\x77','\x5f\x64\x61\x74\x61','\x3c\u88c5\u5907\u7ed1\u5b9a\u89d2\u8272','\x69\x74\x65\x6d','\u884c\u6307\u4ee4\x5f','\x31\x64\x51\x43\x53\x4b\x59','\u5f02\u5e38\uff08','\x6f\x6e\x45\x72\x72\x6f\x72','\x3c\u7d2f\u8ba1\u6d88\u8d39\u68c0\u6d4b','\x5f\x74\x6e\x71\x79\x5f\x70\x73\x70\x74','\x66\x72\x6f\x6d','\x72\x65\x70\x6c\x61\x63\x65','\x69\x73\x41\x72\x72\x61\x79','\u5bc6\u6587\u683c\u5f0f\u4e0d\u6b63\u786e','\u68c0\u6d4b\u5230\u4f5c\u54c1\u5206\u4eab\u5230\u4e66\u5708\u4f46\u672a\u542f\u7528\u4e66\u5708\u63d2\u4ef6\uff0c\u8bf7\u4f5c\u8005\u68c0\u67e5\u914d\u7f6e\uff01','\x44\x61\x74\x61\x4d\x61\x6e\x61\x67\x65\x72','\x70\x72\x69\x6e\x74\x45\x72\x72\x6f\x72','\x63\x6f\x64\x65','\x5f\x74\x6e\x77\x43\x68\x61\x74\x49\x6e\x66\x6f','\x63\x61\x74\x63\x68\x45\x78\x63\x65\x70\x74\x69\x6f\x6e','\x6c\x6f\x67','\x6e\x6f\x74\x20\x74\x6e\x77\x65\x62','\x5f\x65\x78\x70','\x73\x75\x62\x73\x74\x72','\x5f\x62\x75\x79\x57\x69\x6e\x64\x6f\x77','\x28\x6d\x76\x7a','\x77\x69\x6e\x64\x6f\x77\x2e\x47\x61\x6d\x65\x5f\x5a\x42\x5f\x45\x72\x72\x6f\x72','\u516c\u5171\u3010','\x6b\x69\x6e\x64','\x70\x61\x72\x73\x65','\x6d\x65\x6d\x62\x65\x72\x73','\x77\x69\x6e\x64\x6f\x77\x2e\u540c\u80fd\u672a\u767b\u5f55\u65f6\u9690\u85cf\u5b58\u6863','\x72\x65\x77\x61\x72\x64\x73','\x73\x65\x6c\x65\x63\x74','\x65\x76\x65\x72\x79','\x5f\x67\x65\x74\x54\x6e\x77\x47\x61\x69\x6e\x44\x61\x74\x61','\x74\x72\x69\x6d','\x7a\x49\x6e\x64\x65\x78','\x5f\x6e\x61\x6d\x65','\x5f\x67\x6f\x6c\x64','\x63\x75\x72\x72\x65\x6e\x74\x43\x6f\x6d\x6d\x61\x6e\x64','\x5f\x63\x68\x65\x63\x6b\x54\x6e\x7a\x62\x4d\x61\x78\x49\x74\x65\x6d','\x63\x61\x74\x63\x68','\x6d\x61\x70','\x73\x70\x6c\x69\x74','\x32\x30\x41\x59\x6e\x57\x52\x68','\x64\x72\x6f\x70\x49\x74\x65\x6d\x73','\x4e\x50\x43\u3010','\x65\x78\x70','\x69\x74\x79\x70\x65\x49\x64','\x67\x65\x74\x45\x6c\x65\x6d\x65\x6e\x74\x73\x42\x79\x54\x61\x67\x4e\x61\x6d\x65','\x77\x69\x64\x74\x68','\x64\x6f\x42\x75\x79','\x5f\x6d\x65\x74\x61\x49\x64','\x5f\x42\x75\x79\x4f\x6b\x5f\x31\x32\x39\x39\x39','\u3011\u7684\u3010\u88c5\u5907\u5217\u8868\u3011\u5f02\u5e38\uff08','\x67\x61\x69\x6e\x44\x72\x6f\x70\x49\x74\x65\x6d\x73','\x5f\x74\x6e\x71\x79\x5f\x70\x61\x72\x61\x6d\x65\x74\x65\x72\x73','\x63\x72\x65\x61\x74\x65\x44\x69\x73\x70\x6c\x61\x79\x4f\x62\x6a\x65\x63\x74\x73','\x5f\x6f\x62\x66\x5f\x70\x69\x64','\x5f\x73\x6b\x69\x6c\x6c\x73\x5f\x31\x32\x39\x39\x39','\x5f\x42\x75\x79\x43\x61\x6e\x63\x65\x6c\x5f\x31\x32\x39\x39\x39','\x5f\x6c\x65\x69\x43\x68\x6f\x6e\x67\x50\x72\x69\x63\x65','\u3011\x20\x2d\x20\u64cd\u4f5c\u51cf\u5c11\u65f6\u51fa\u73b0\u8d1f\u6570','\x62\x73\x49\x64','\u3011\u7684\u3010\u6280\u80fd\u5217\u8868\u3011\u5f02\u5e38\uff08','\x65\x76\x65\x6e\x74','\x24\x67\x61\x6d\x65\x50\x61\x72\x74\x79','\u3011\u7684\u3010\u7b49\u7ea7\u3011','\x28\x28\x28\x2e\x2b\x29\x2b\x29\x2b\x29\x2b\x24','\x69\x6e\x64\x65\x78','\x70\x61\x72\x74\x79','\x61\x64\x64\x47\x6c\x6f\x62\x61\x6c\x45\x72\x72\x6f\x72\x50\x61\x6e\x65\x6c\x54\x65\x78\x74\x4c\x69\x6e\x65','\x62\x75\x79','\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73','\x73\x65\x74\x41\x63\x74\x6f\x72','\x6d\x61\x69\x6c','\x5f\x65\x6e\x65\x6d\x79\x42\x6f\x6f\x6b','\x5f\x63\x6c\x61\x73\x73\x49\x64','\x67\x6f\x6c\x64','\x5f\x73\x77\x69\x74\x63\x68\x53\x74\x72\x65\x74\x63\x68\x4d\x6f\x64\x65','\x63\x61\x6c\x6c','\x63\x68\x65\x63\x6b\x41\x6c\x6c\x42\x69\x6e\x64\x55\x73\x65\x72','\x74\x69\x6c\x65\x6d\x61\x70','\x6a\x6f\x69\x6e','\x5f\x62\x75\x79\x4d\x61\x6c\x6c\x52\x65\x63\x6f\x72\x64\x73','\x3c\u4ec5\u5546\u57ce\u8d2d\u4e70\u83b7\u5f97','\x5d\u7591\u4f3c\u88ab\u7be1\u6539\uff08','\x5f\x69\x74\x65\x6d\x49\x64','\x77\x61\x72\x6e','\u89d2\u8272\u3010','\x5f\x70\x61\x72\x74\x79\x41\x63\x74\x6f\x72\x57\x69\x6e\x64\x6f\x77\x41\x63\x74\x6f\x72','\u5185\u5b58\u5f02\u5e38\u62e6\u622a\uff1a\u3010\u5730\u56fe','\x69\x73\x41\x72\x6d\x6f\x72','\x6d\x69\x6e','\x45\x6e\x74\x69\x74\x79\x49\x44','\x20\x2d\x20\x54\x6e','\x6c\x69\x73\x74','\x74\x69\x6c\x65\x73\x65\x74\x4e\x61\x6d\x65\x73','\u529f\u80fd\u6b63\u5728\u7ef4\u62a4\u4e2d\u3002\u3002','\x3c\u4ec5\u5546\u57ce\u8d2d\u4e70\u83b7\u5f97\x3e','\x5f\x72\x65\x71\x75\x65\x73\x74\x46\x75\x6c\x6c\x53\x63\x72\x65\x65\x6e','\x64\x65\x6e\x6f\x6d\x69\x6e\x61\x74\x6f\x72','\x61\x70\x69\x5f\x41\x64\x64\x4c\x6f\x67','\x6f\x6e\x42\x75\x79\x43\x61\x6e\x63\x65\x6c','\x6c\x65\x6e\x67\x74\x68','\u961f\u4f0d\u3010\u91d1\u94b1\u3011','\x66\x6c\x61\x67\x73','\x5f\x61\x63\x74\x6f\x72\x53\x74\x6f\x72\x61\x67\x65','\x67\x61\x69\x6e\x47\x6f\x6c\x64','\x65\x71\x75\x69\x70\x73','\x57\x65\x62\x67\x65\x74\x42\x72\x6f\x77\x73\x65\x72\x55\x49','\x66\x75\x6c\x6c\x44\x69\x76','\x33\x36\x33\x33\x39\x32\x37\x71\x41\x75\x4c\x74\x67','\x73\x74\x61\x72\x74','\x41\x75\x74\x68\x6f\x72\x49\x64','\uff08\u8bf7\u5148\u5728\u6807\u9898\u754c\u9762\u3010','\x5f\x69\x74\x65\x6d','\x6f\x6e\x53\x63\x65\x6e\x65\x53\x74\x61\x72\x74','\x32\x30\x32\x36\x30\x36\x33\x30'];_bat_c66_0y=function(){return v7;};return _bat_c66_0y();}const _bat_c66_0n8=_bat_c66_0v;(function(o,n){const n5=_bat_c66_0v,y=o();while(!![]){try{const v=parseInt(n5(0x28a))/0x1*(-parseInt(n5(0x1ac))/0x2)+parseInt(n5(0x27c))/0x3*(parseInt(n5(0x1e0))/0x4)+-parseInt(n5(0x1bf))/0x5*(-parseInt(n5(0x1f4))/0x6)+parseInt(n5(0x27b))/0x7+-parseInt(n5(0x251))/0x8*(parseInt(n5(0x1c9))/0x9)+-parseInt(n5(0x2b2))/0xa*(parseInt(n5(0x160))/0xb)+parseInt(n5(0x209))/0xc*(parseInt(n5(0x208))/0xd);if(v===n)break;else y['push'](y['shift']());}catch(R){y['push'](y['shift']());}}}(_bat_c66_0y,0x6c31b));const _bat_c66_0n=(function(){let o=!![];return function(n,y){const v=o?function(){const n6=_bat_c66_0v;if(y){const R=y[n6(0x19f)](n,arguments);return y=null,R;}}:function(){};return o=![],v;};}()),_bat_c66_0o=_bat_c66_0n(this,function(){const n7=_bat_c66_0v;return _bat_c66_0o[n7(0x259)]()[n7(0x1cf)](n7(0x134))[n7(0x259)]()[n7(0x215)](_bat_c66_0o)[n7(0x1cf)](n7(0x134));});function _bat_c66_0v(o,n){const y=_bat_c66_0y();return _bat_c66_0v=function(v,R){v=v-0x129;let j=y[v];return j;},_bat_c66_0v(o,n);}_bat_c66_0o(),window[_bat_c66_0n8(0x299)]=window[_bat_c66_0n8(0x299)]||console[_bat_c66_0n8(0x299)][_bat_c66_0n8(0x271)](console),window[_bat_c66_0n8(0x1e8)](_bat_c66_0n8(0x255),()=>{const n9=_bat_c66_0n8;if(typeof SceneManager==n9(0x20c))return;if(window[n9(0x205)])setTimeout(()=>{TnApi['\x5f\x67\x65\x74\x53\x65\x72\x76\x65\x72\x54\x69\x6d\x65']();},0x64);if(typeof DataManager!=n9(0x20c))window[n9(0x294)]=DataManager;if(typeof SceneManager!=n9(0x20c))window[n9(0x1db)]=SceneManager;SceneManager[n9(0x20b)]=function(){const no=n9;return no(0x21b);},SceneManager[n9(0x269)]=function(){return![];},SceneManager[n9(0x25a)]=function(){return!![];};var o=SceneManager[n9(0x16b)];SceneManager[n9(0x16b)]=function(C){const nn=n9;if(C[nn(0x1c5)]==='\x46\x35')return __p2MsgToWindow(nn(0x175));o[nn(0x140)](this,C);};if(['\x6e\x77',n9(0x221)][n9(0x2a7)](C=>!!window[C]))return throwMaskError(n9(0x1ea));Utils[n9(0x264)]=function(){return![];},['\x6e\x77',n9(0x1a4),n9(0x221)][n9(0x219)](C=>window[C]=undefined),Utils[n9(0x245)]=function(){return!![];},Graphics[n9(0x278)]=function(){return!![];};var n=SceneManager['\x67\x6f\x74\x6f'];SceneManager[n9(0x202)]=function(C){const ny=n9;if(window['\x24\x67\x61\x6d\x65\x54\x65\x6d\x70']&&!$gameTemp[ny(0x141)](this[ny(0x1b2)]=C))return![];if(Graphics&&!Graphics['\x5f\x73\x74\x72\x65\x74\x63\x68\x45\x6e\x61\x62\x6c\x65\x64'])Graphics[ny(0x13f)]();return n[ny(0x19f)](this,arguments);};var y=Graphics[n9(0x1bd)];Graphics[n9(0x1bd)]=function(){const nv=n9;window[nv(0x19d)]&&this[nv(0x2b8)]&&this[nv(0x18f)]&&!SceneManager[nv(0x1e7)]&&(SceneManager[nv(0x1e7)]=!![],window['\x5f\x5f\x70\x32\x4d\x73\x67\x54\x6f\x57\x69\x6e\x64\x6f\x77']&&__p2MsgToWindow(nv(0x1b0),Graphics[nv(0x2b8)],Graphics['\x68\x65\x69\x67\x68\x74'])),y[nv(0x19f)](this,arguments);},AudioManager[n9(0x27e)]=function(){const nR=n9;return nR(0x25f);},WebAudio[n9(0x242)]=function(){return!![];},Utils[n9(0x26c)]=function(){return!![];};var v=Bitmap['\x6c\x6f\x61\x64'];Bitmap[n9(0x255)]=function(C){const nj=n9;var F=v[nj(0x19f)](this,arguments);return F[nj(0x19b)][nj(0x193)]='',F;};var R=Bitmap[n9(0x16e)]['\x5f\x72\x65\x71\x75\x65\x73\x74\x49\x6d\x61\x67\x65'];Bitmap[n9(0x16e)][n9(0x228)]=function(C){const ni=n9;R[ni(0x140)](this,C),this[ni(0x19b)][ni(0x193)]='';};var j=Graphics[n9(0x24a)];Graphics[n9(0x24a)]=function(C){const nP=n9;if(this[nP(0x1af)]<0x0)this[nP(0x1af)]=0x0;j[nP(0x19f)](this,arguments);};var i=Graphics[n9(0x295)];Graphics[n9(0x295)]=function(C,F,I=null){const nU=n9;if(typeof arguments[0x0]==nU(0x1e4))arguments[0x0]=decodeURIComponent(arguments[0x0]);if(typeof arguments[0x1]==nU(0x1e4)){arguments[0x1]=decodeURIComponent(arguments[0x1]);if(arguments[0x1]&&arguments[0x1][nU(0x20f)](nU(0x26e)))arguments[0x1]=arguments[0x1]+(nU(0x163)+(TextManager[nU(0x1e1)]||'\u8bbe\u7f6e')+nU(0x263));if(arguments[0x1]&&arguments[0x1][nU(0x20f)]('\x61\x69\x6c\x65\x64\x20\x74\x6f\x20\x69\x6e\x69\x74\x69\x61\x6c\x69\x7a\x65\x20\x67\x72\x61\x70\x68\x69\x63\x73'))arguments[0x1]=arguments[0x1]+nU(0x220);}i[nU(0x19f)](this,arguments);};try{if(Utils['\x52\x50\x47\x4d\x41\x4b\x45\x52\x5f\x4e\x41\x4d\x45']=='\x4d\x56'){var P=PIXI[n9(0x142)][n9(0x1f5)][n9(0x1f2)];PIXI[n9(0x142)]['\x73\x68\x61\x64\x65\x72\x47\x65\x6e\x65\x72\x61\x74\x6f\x72'][n9(0x1f2)]=function(){const nN=n9;return typeof arguments[0x1]==nN(0x1e4)&&arguments[0x1][nN(0x283)](nN(0x17b))==0x0&&(arguments[0x1]='\x23\x69\x66\x64\x65\x66\x20\x47\x4c\x5f\x46\x52\x41\x47\x4d\x45\x4e\x54\x5f\x50\x52\x45\x43\x49\x53\x49\x4f\x4e\x5f\x48\x49\x47\x48\x0a\x70\x72\x65\x63\x69\x73\x69\x6f\x6e\x20\x68\x69\x67\x68\x70\x20\x66\x6c\x6f\x61\x74\x3b\x0a\x23\x65\x6c\x73\x65\x0a\x70\x72\x65\x63\x69\x73\x69\x6f\x6e\x20\x6d\x65\x64\x69\x75\x6d\x70\x20\x66\x6c\x6f\x61\x74\x3b\x0a\x23\x65\x6e\x64\x69\x66\x0a'+arguments[0x1]),P[nN(0x19f)](this,arguments);};}if(Utils[n9(0x1b9)]=='\x4d\x5a'){!Tilemap['\x52\x65\x6e\x64\x65\x72\x65\x72'][n9(0x16e)][n9(0x1fb)][n9(0x259)]()[n9(0x20f)]('\x70\x72\x65\x63\x69\x73\x69\x6f\x6e\x20\x68\x69\x67\x68\x70\x20\x66\x6c\x6f\x61\x74\x3b')&&(Tilemap[n9(0x21f)][n9(0x16e)][n9(0x1fb)]=function(){const nD=n9;return new PIXI[(nD(0x17c))](PIXI[nD(0x244)][nD(0x28f)](nD(0x1ff),nD(0x188)),{'\x75\x53\x61\x6d\x70\x6c\x65\x72\x30':0x0,'\x75\x53\x61\x6d\x70\x6c\x65\x72\x31':0x0,'\x75\x53\x61\x6d\x70\x6c\x65\x72\x32':0x0,'\x75\x50\x72\x6f\x6a\x65\x63\x74\x69\x6f\x6e\x4d\x61\x74\x72\x69\x78':new PIXI[(nD(0x1c7))]()});});var U=Window_Selectable[n9(0x16e)][n9(0x2a6)];Window_Selectable[n9(0x16e)]['\x73\x65\x6c\x65\x63\x74']=function(C){const nh=n9;let F=C!=this[nh(0x216)]||!this[nh(0x27a)];if(F)U[nh(0x140)](this,C);};}}catch(C){console[n9(0x241)](C);}if(!TnUser[n9(0x233)]&&!OS[n9(0x1c3)])console['\x6c\x6f\x67']=console[n9(0x19e)]=console['\x65\x72\x72\x6f\x72']=console[n9(0x148)]=console[n9(0x239)]=console[n9(0x272)]=function(){};window[n9(0x15e)]=window[n9(0x15e)]||function(){},setTimeout(()=>{const ne=n9;var F=document[ne(0x2b7)](ne(0x1ba));for(var I=F['\x6c\x65\x6e\x67\x74\x68']-0x1;I>=0x0;I--){F[I][ne(0x1b6)]();}},0x1388);var N=document[n9(0x17e)](n9(0x15f))[0x0],D=Graphics['\x5f\x6d\x6f\x64\x69\x66\x79\x45\x78\x69\x73\x74\x69\x6e\x67\x45\x6c\x65\x6d\x65\x6e\x74\x73'];Graphics['\x5f\x6d\x6f\x64\x69\x66\x79\x45\x78\x69\x73\x74\x69\x6e\x67\x45\x6c\x65\x6d\x65\x6e\x74\x73']=function(){const nw=n9;D[nw(0x140)](this);if(N)N[nw(0x248)][nw(0x2aa)]=0x3;};var h=SceneManager[n9(0x165)];SceneManager['\x6f\x6e\x53\x63\x65\x6e\x65\x53\x74\x61\x72\x74']=function(){const nT=n9;h[nT(0x19f)](this,arguments),!(this[nT(0x1ae)]instanceof Scene_Boot)&&(window[nT(0x226)]&&onGameSceneStart(N),N=null);};var w=Graphics[n9(0x23b)];Graphics['\x65\x6e\x64\x4c\x6f\x61\x64\x69\x6e\x67']=function(){const nr=n9;w[nr(0x19f)](this,arguments),window[nr(0x226)]&&onGameSceneStart(N),N=null;},log(n9(0x21a));if(window['\x47\x46']&&GF[n9(0x213)]&&GF['\x43\x4f\x50\x53'][n9(0x26f)]){let F=DataManager['\x65\x78\x74\x72\x61\x63\x74\x53\x61\x76\x65\x43\x6f\x6e\x74\x65\x6e\x74\x73'];DataManager[n9(0x171)]=function(I){const ns=n9;if(I[ns(0x1d0)])I[ns(0x1d0)]['\x5f\x5f\x70\x72\x6f\x74\x6f\x5f\x5f']=Game_Parties[ns(0x16e)];return F[ns(0x19f)](this,arguments);};}let T=Game_System[n9(0x16e)][n9(0x247)];Game_System['\x70\x72\x6f\x74\x6f\x74\x79\x70\x65'][n9(0x247)]=function(){const nx=n9;T['\x61\x70\x70\x6c\x79'](this,arguments),this[nx(0x13c)]&&this['\x5f\x65\x6e\x65\x6d\x79\x42\x6f\x6f\x6b'][nx(0x1e2)]&&(this[nx(0x13c)][nx(0x1d1)]=EnemyBook[nx(0x16e)],this[nx(0x13c)][nx(0x1e2)][nx(0x219)](I=>{const nZ=nx;if(I)I[nZ(0x1d1)]=EnemyBookPage[nZ(0x16e)];}));};let r=DataManager['\x65\x78\x74\x72\x61\x63\x74\x53\x61\x76\x65\x43\x6f\x6e\x74\x65\x6e\x74\x73'];DataManager['\x65\x78\x74\x72\x61\x63\x74\x53\x61\x76\x65\x43\x6f\x6e\x74\x65\x6e\x74\x73']=function(I){const nb=n9;if(I&&I[nb(0x136)]&&!Array[nb(0x291)](I[nb(0x136)][nb(0x1be)])&&I['\x70\x61\x72\x74\x79'][nb(0x1be)]){let m=Object[nb(0x1d3)]({},I[nb(0x136)][nb(0x1be)]);if(Object[nb(0x246)](m)[nb(0x158)]){I[nb(0x136)][nb(0x1be)]=[];for(let L in m){I[nb(0x136)]['\x5f\x61\x63\x74\x6f\x72\x73'][Number(L)]=m[L];}}}let f=r['\x61\x70\x70\x6c\x79'](this,arguments),M=['\x5f\x61\x63\x74\x6f\x72\x73',nb(0x25e),nb(0x1a8),'\x5f\x77\x65\x61\x70\x6f\x6e\x73'],p=[nb(0x1de)],E=function(u,G){u[G]==null&&u['\x5f'+G]!=null&&(u[G]=u['\x5f'+G],delete u['\x5f'+G]);};return M[nb(0x219)](u=>{E($gameParty,u);}),[[nb(0x2ac),$gameParty],['\x5f\x74\x68\x72\x6f\x75\x67\x68',$gamePlayer],[nb(0x187),$gameSystem]][nb(0x219)](u=>{E(u[0x1],u[0x0]);}),$gameActors[nb(0x286)][nb(0x219)](u=>{u&&p['\x66\x6f\x72\x45\x61\x63\x68'](G=>{E(u,G);});}),f;};let s=async function(I){const nl=n9;if(SceneManager[nl(0x1c1)])return;let f,M;try{if(!f&&I[nl(0x19c)])f=I[nl(0x19c)];else{if(!f&&I[nl(0x241)]&&I['\x65\x72\x72\x6f\x72']['\x73\x74\x61\x63\x6b']){if(I[nl(0x241)][nl(0x19c)][nl(0x24b)](I[nl(0x241)][nl(0x259)]()))f=I['\x65\x72\x72\x6f\x72'][nl(0x19c)];else f=I[nl(0x241)]['\x74\x6f\x53\x74\x72\x69\x6e\x67']()+'\x0a'+I[nl(0x241)]['\x73\x74\x61\x63\x6b'];}}if(!f&&I[nl(0x282)])f=I[nl(0x282)]?.[nl(0x174)];if(!f&&I[nl(0x174)])f=I['\x6d\x65\x73\x73\x61\x67\x65']+nl(0x284)+I[nl(0x1ee)]+'\x29\x0a'+JSON[nl(0x230)](I);M=String(f||I)[nl(0x252)](0x0,0x7d0);if(M[nl(0x24b)](nl(0x29a)))return;}catch(p){M=nl(0x2af)+p[nl(0x174)]+'\x2d'+String(I);}M=M[nl(0x290)](/(blob|http|https):[^)]+(?=:\d+:\d+\))/g,nl(0x217)),window[nl(0x156)]&&api_AddLog(I[nl(0x19c)]=M);};if(!SceneManager['\x63\x61\x74\x63\x68\x45\x78\x63\x65\x70\x74\x69\x6f\x6e'][n9(0x259)]()[n9(0x20f)]('\x61\x70\x69\x5f\x41\x64\x64\x4c\x6f\x67')){let I=SceneManager[n9(0x298)];SceneManager[n9(0x298)]=function(f){s(f),I['\x61\x70\x70\x6c\x79'](this,arguments);};}let x=SceneManager[n9(0x28c)];SceneManager['\x6f\x6e\x45\x72\x72\x6f\x72']=function(f){const nH=n9;s(f),x[nH(0x19f)](this,arguments);};let Z=Graphics[n9(0x1ef)];Graphics['\x70\x72\x6f\x63\x65\x73\x73\x45\x72\x72\x6f\x72\x53\x74\x61\x63\x6b\x4d\x65\x73\x73\x61\x67\x65']=function(f){const nS=n9;let M=Z[nS(0x19f)](this,arguments);if(M)for(let p=M[nS(0x158)]-0x1;p>0x0;p--){M[p]&&M[p]['\x69\x6e\x63\x6c\x75\x64\x65\x73'](nS(0x24d))&&!M[p][nS(0x24b)](nS(0x29e))&&M['\x73\x70\x6c\x69\x63\x65'](p,0x1);}return M;};let b='',l=(f,M)=>{const nK=n9;if(b==f||SceneManager[nK(0x1c1)])return;try{TnApi[nK(0x156)](M||'\x7a\x75\x6f\x62\x69',''+f,()=>{});}catch(E){};b=f;let p=new Error(f+nK(0x17d));console[nK(0x241)](p),Graphics['\x70\x72\x69\x6e\x74\x45\x72\x72\x6f\x72'](nK(0x18e),p[nK(0x174)],p),exitSceneManager();throw p;return![];},H=function(f){const nz=n9;return(f[nz(0x2b6)]!=null?'\x49':f[nz(0x256)]!=null?'\x57':f['\x61\x74\x79\x70\x65\x49\x64']!=null?'\x41':f[nz(0x195)]!=null?'\x53':f[nz(0x13d)]!=null?'\x4d':'\x4f')+f['\x69\x64'];},S=function(f){const na=n9;if(!f)return null;if(f[0x0]=='\x49')return $dataItems[Number(f[na(0x29c)](0x1)[na(0x2b1)]('\x2a')[0x0])];if(f[0x0]=='\x57')return $dataWeapons[Number(f[na(0x29c)](0x1)[na(0x2b1)]('\x2a')[0x0])];if(f[0x0]=='\x41')return $dataArmors[Number(f[na(0x29c)](0x1)[na(0x2b1)]('\x2a')[0x0])];if(f[0x0]=='\x53')return $dataSkills[Number(f[na(0x29c)](0x1)['\x73\x70\x6c\x69\x74']('\x2a')[0x0])];return null;},K=f=>DataManager[n9(0x212)](f)?$dataItems:DataManager[n9(0x194)](f)?$dataWeapons:DataManager[n9(0x14c)](f)?$dataArmors:null,z=[0x15b4,0x22b4,0x4],a=function(){const nq=n9;if(TnUser['\x49\x73\x57\x68\x69\x74\x65'])return!![];return z[nq(0x20f)](TnUser[nq(0x181)]);},q=function(){const nW=n9;if(!TnUser[nW(0x22d)]||[0x7f]['\x63\x6f\x6e\x74\x61\x69\x6e\x73'](TnUser[nW(0x16f)]))return!![];if([0x4dcb,0x58a8]['\x69\x6e\x63\x6c\x75\x64\x65\x73'](TnUser[nW(0x162)]))return!![];return![];},W=function(){const nV=n9;let f=0x0;var M=Scene_Map[nV(0x16e)][nV(0x129)];Scene_Map['\x70\x72\x6f\x74\x6f\x74\x79\x70\x65'][nV(0x129)]=function(){const nQ=nV;M[nQ(0x140)](this);if(TnUser[nQ(0x16f)]==0x7f)return;delete $gameParty[nQ(0x1ad)];if(!$gameParty['\x5f\x62\x75\x79\x4d\x61\x6c\x6c\x52\x65\x63\x6f\x72\x64\x73']&&f==0x2)f=0x0;if(f==0x0&&TnUser[nQ(0x240)]&&TnUser[nQ(0x1d9)]){f=0x1;let oa=new Promise(oQ=>TnApi[nQ(0x186)](oQ,0x0)),oq=new Promise(oQ=>TnApi['\x61\x70\x69\x5f\x52\x65\x74\x75\x72\x6e\x53\x68\x6f\x70\x49\x74\x65\x6d'](oQ,0x0)),oW=new Promise(oQ=>TnApi['\x61\x70\x69\x5f\x47\x65\x74\x47\x61\x6d\x65\x47\x69\x66\x74\x4c\x69\x73\x74'](oQ,0x0,0x1)),oV=new Promise(oQ=>TnApi[nQ(0x275)](oQ,0x0,0x1));Promise[nQ(0x1ca)]([oa,oq,oW,oV])['\x74\x68\x65\x6e'](oQ=>{const ng=nQ;let [og,od,ok,ot]=oQ;f=0x2;let oO=oQ['\x66\x69\x6e\x64'](oI=>oI[ng(0x1cb)]);if(oO)return alert(oO['\x4d\x65\x73\x73\x61\x67\x65']),f=0x0;$gameParty['\x5f\x72\x65\x66\x72\x65\x73\x68\x4d\x61\x6c\x6c\x42\x75\x79\x43\x6f\x75\x6e\x74'](od[ng(0x268)][ng(0x243)][ng(0x20a)](oI=>oI['\x49\x74\x65\x6d']));var oC=$gameParty[ng(0x2a8)]('\x6d\x61\x69\x6c'),oF={};ok[ng(0x268)]['\x66\x6f\x72\x45\x61\x63\x68'](oI=>oF[oI['\x45\x6e\x74\x69\x74\x79\x49\x44']]=oI);for(const oI in oC){if(oC[oI][ng(0x232)]&&(!oF[oI]||oC[oI][ng(0x1d7)]!=oF[oI][ng(0x1d7)])){if(isNaN(oI)||!oC[oI][ng(0x250)]){delete oC[oI];continue;};try{return TnApi[ng(0x156)](ng(0x237),''+oI);}catch(of){};}}var oC=$gameParty['\x5f\x67\x65\x74\x54\x6e\x77\x47\x61\x69\x6e\x44\x61\x74\x61'](ng(0x22e)),oF={};ot[ng(0x268)][ng(0x219)](oM=>oF[oM[ng(0x14e)]]=oM);for(const oM in oC){if(!oF[oM]||oC[oM][ng(0x2a5)]!=oF[oM][ng(0x1d7)]){try{return TnApi['\x61\x70\x69\x5f\x41\x64\x64\x4c\x6f\x67']('\u9650\u65f6\u5339\u914d\u5931\u8d25',''+oM);}catch(op){};}}$gameTemp[ng(0x141)](Scene_Map);});}};let p={},E={},m={},L={},u={},G,c,A;Object.defineProperty(Game_Temp.prototype,'checkAllBindUser',{configurable:true,writable:true,value:function(){return true}});let Y,B=DataManager[nV(0x19a)];DataManager[nV(0x19a)]=function(oa){const nI=nV;if(!$gameTemp['\x63\x68\x65\x63\x6b\x41\x6c\x6c\x42\x69\x6e\x64\x55\x73\x65\x72']())return![];return B[nI(0x19f)](this,arguments);};let J=DataManager['\x6f\x6e\x4c\x6f\x61\x64'];DataManager[nV(0x276)]=function(oa){const nf=nV;let oq=J[nf(0x19f)](this,arguments);if(oa===$dataMap)$dataMap[nf(0x273)][nf(0x219)](oW=>{const nM=nf;if(!oW)return;if(oW[nM(0x211)]instanceof Array)oW[nM(0x211)]['\x66\x6f\x72\x45\x61\x63\x68'](oV=>{const np=nM;oV&&oV[np(0x150)]['\x66\x6f\x72\x45\x61\x63\x68'](oQ=>{o2(oQ,oW,0x1);});});});else{if(oa===$dataTroops)$dataTroops['\x66\x6f\x72\x45\x61\x63\x68'](oW=>{const nE=nf;if(!oW)return;if(oW[nE(0x211)]instanceof Array)oW['\x70\x61\x67\x65\x73'][nE(0x219)](oV=>{const nm=nE;oV&&oV[nm(0x150)][nm(0x219)](oQ=>{o2(oQ,oW,0x3);});});});else{if(oa===$dataCommonEvents)$dataCommonEvents[nf(0x219)](oW=>{const nL=nf;if(!oW)return;if(oW['\x6c\x69\x73\x74']instanceof Array)oW[nL(0x150)][nL(0x219)](oV=>{o2(oV,oW,0x2);});});else{if(oa===$dataActors||oa===$dataItems||oa===$dataWeapons||oa===$dataArmors)oa[nf(0x219)](oW=>{const nu=nf;if(!oW||!oW[nu(0x207)])return;let oV=oW[nu(0x1b8)],oQ=String(oV);Reflect[nu(0x1f6)](oW,nu(0x17a),{'\x76\x61\x6c\x75\x65':''+oW['\x69\x64'],'\x65\x6e\x75\x6d\x65\x72\x61\x62\x6c\x65':![],'\x63\x6f\x6e\x66\x69\x67\x75\x72\x61\x62\x6c\x65':![]}),oV!=null&&Reflect[nu(0x1f6)](oW,nu(0x1b8),{'\x67\x65\x74'(){return Number(oQ)||0x0;},'\x73\x65\x74'(og){oQ=String(og);},'\x65\x6e\x75\x6d\x65\x72\x61\x62\x6c\x65':!![]});}),X(oa);else oa===$dataClasses&&oa[nf(0x219)](oW=>{const nG=nf;if(!oW||!oW['\x6c\x65\x61\x72\x6e\x69\x6e\x67\x73'])return;if(Array[nG(0x291)](oW[nG(0x1e5)]))oW[nG(0x1e5)]['\x66\x6f\x72\x45\x61\x63\x68']((oV,oQ)=>{const nc=nG;let og='\x42\x53'+(oV[nc(0x12f)]=oV['\x73\x6b\x69\x6c\x6c\x49\x64']);Reflect['\x64\x65\x66\x69\x6e\x65\x50\x72\x6f\x70\x65\x72\x74\x79'](oV,nc(0x1a5),{'\x67\x65\x74'(){const nA=nc;let od=Number(og[nA(0x252)](0x2));if(od==this[nA(0x12f)])return od;return l(nA(0x1d5)+oW['\x6e\x61\x6d\x65']+nA(0x249)+(oQ+0x1)+nA(0x146)+od+nA(0x204)+this['\x62\x73\x49\x64']+'\uff09');},'\x73\x65\x74'(od){og='\x42\x53'+(this['\x62\x73\x49\x64']=od);},'\x65\x6e\x75\x6d\x65\x72\x61\x62\x6c\x65':!![]});});});}}}return oq;};let X=function(oa){const nY=nV;if(oa===$dataItems||oa===$dataSkills)oa[nY(0x219)](oq=>{const nB=nY;if(!oq||!oq[nB(0x21e)])return;if(Array[nB(0x291)](oq['\x65\x66\x66\x65\x63\x74\x73']))oq[nB(0x21e)][nB(0x219)](oW=>{const nJ=nB;Reflect[nJ(0x1f6)](oW,nJ(0x1fe),{'\x76\x61\x6c\x75\x65':oW[nJ(0x296)]+'\x2d'+oW[nJ(0x266)],'\x65\x6e\x75\x6d\x65\x72\x61\x62\x6c\x65':![],'\x63\x6f\x6e\x66\x69\x67\x75\x72\x61\x62\x6c\x65':![]});});});},o0=Game_Action['\x70\x72\x6f\x74\x6f\x74\x79\x70\x65']['\x61\x70\x70\x6c\x79\x49\x74\x65\x6d\x45\x66\x66\x65\x63\x74'];Game_Action[nV(0x16e)][nV(0x1eb)]=function(oa,oq){const nX=nV;let oW=this['\x69\x74\x65\x6d']();if(oW&&oq&&oq[nX(0x1fe)]&&oq['\x5f\x7a\x62\x5f\x73\x74\x72']!=oq[nX(0x296)]+'\x2d'+oq['\x64\x61\x74\x61\x49\x64'])return l(nX(0x1a7)+oW[nX(0x207)]+nX(0x1f0)+oq[nX(0x1fe)]+nX(0x204)+oq[nX(0x296)]+'\x2d'+oq['\x64\x61\x74\x61\x49\x64']+'\uff09');return o0[nX(0x19f)](this,arguments);};let o1='\x23'+String(Date['\x6e\x6f\x77']())[nV(0x252)](0x9),o2=function(oa,oq,oW){const y0=nV;if(!oa||oa[y0(0x2be)])return;(oa[y0(0x296)]>=0x7d&&oa['\x63\x6f\x64\x65']<=0x81||[0x12e,0x139,0x13b,0x13c,0x13d,0x13e,0x13f,0x25d][y0(0x24b)](oa['\x63\x6f\x64\x65']))&&(oa[y0(0x28e)]=o1,oa['\x5f\x74\x6e\x71\x79\x5f\x70\x61\x72\x61\x6d\x65\x74\x65\x72\x73']=btoa(oa[y0(0x1fd)][y0(0x143)](o1)),oa['\x5f\x74\x6e\x71\x79\x5f\x65\x76\x65\x6e\x74\x5f\x73\x6f\x75\x72\x63\x65']=!oq?'\u672a\u77e5':oW==0x1?'\u5730\u56fe'+$gameMap[y0(0x27f)]()+y0(0x2b4)+oq['\x69\x64']+'\u3011':oW==0x3?y0(0x277)+oq['\x69\x64']+'\u3011':y0(0x2a0)+oq['\x69\x64']+'\u3011');},o3=Game_Interpreter[nV(0x16e)][nV(0x2ad)];Game_Interpreter[nV(0x16e)][nV(0x2ad)]=function(){const y1=nV;let oa=this[y1(0x262)][this[y1(0x216)]];o2(oa);if(oa&&oa[y1(0x28e)]&&btoa(oa['\x70\x61\x72\x61\x6d\x65\x74\x65\x72\x73'][y1(0x143)](oa[y1(0x28e)]))!=oa['\x5f\x74\x6e\x71\x79\x5f\x70\x61\x72\x61\x6d\x65\x74\x65\x72\x73']){let oq=y1(0x18d)+oa[y1(0x198)]+'\x20\x2d\x20\u7b2c'+(this[y1(0x216)]+0x1)+y1(0x289)+oa[y1(0x296)]+y1(0x176)+atob(oa[y1(0x2be)])[y1(0x2b1)](o1)+'\u2192'+oa[y1(0x1fd)]+'\uff09';return l(oq);}return o3['\x61\x70\x70\x6c\x79'](this,arguments);};let o4=Game_Interpreter[nV(0x16e)]['\x6f\x70\x65\x72\x61\x74\x65\x56\x61\x6c\x75\x65'];Game_Interpreter[nV(0x16e)]['\x6f\x70\x65\x72\x61\x74\x65\x56\x61\x6c\x75\x65']=function(oa,oq,oW){const y2=nV;var oV=oq===0x0?oW:$gameVariables[y2(0x1f1)](oW);if(oa==0x1&&oV<0x0){let oQ=y2(0x182)+$gameMap[y2(0x131)](this[y2(0x1a2)])[y2(0x131)]()['\x6e\x61\x6d\x65']+y2(0x12e);return l(oQ);}return o4[y2(0x19f)](this,arguments);},Window_ShopBuy[nV(0x16e)][nV(0x203)]=function(oa,oq){const y3=nV;let oW=JSON[y3(0x230)](this[y3(0x139)]);if(!this[y3(0x1bb)])this['\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73\x5f\x7a\x62\x5f']=oW;if(this[y3(0x1bb)]!=oW||oq<0x0)return l('\u5185\u5b58\u5f02\u5e38\u62e6\u622a\uff1a\u3010\u5730\u56fe'+$gameMap[y3(0x27f)]()+'\u3011\u5546\u54c1\u5217\u8868\u7591\u4f3c\u88ab\u7be1\u6539\x2d'+oa);return!![];};let o5=Window_ShopBuy[nV(0x16e)]['\x6d\x61\x6b\x65\x49\x74\x65\x6d\x4c\x69\x73\x74'];Window_ShopBuy['\x70\x72\x6f\x74\x6f\x74\x79\x70\x65'][nV(0x21d)]=function(){const y4=nV;this[y4(0x203)](y4(0x150)),o5[y4(0x19f)](this,arguments);};let o6=function(oa,oq){const y5=nV;let oW=K(oa);if(!oa||!oW)return;let oV=[];oW[y5(0x219)]((og,od)=>og&&og['\x69\x64']===oa['\x69\x64']&&og[y5(0x207)]==oa[y5(0x207)]&&oV['\x70\x75\x73\x68']([od,og['\x69\x64']]));let oQ=oV[y5(0x1a0)](og=>og[0x0]!==og[0x1]);if(oQ){try{TnApi[y5(0x156)](y5(0x1df)+oq+'\x2d'+oa['\x6e\x61\x6d\x65']+'\u3011\u6570\u636e\u5f02\u5e38\u62e6\u622a\uff1a'+oQ[0x0]+y5(0x204)+oQ[0x1],()=>{});}catch(og){};}},o7=Scene_Shop[nV(0x16e)]['\x64\x6f\x42\x75\x79'];Scene_Shop[nV(0x16e)][nV(0x2b9)]=function(){const y6=nV;o6(this[y6(0x164)],y6(0x138));if(this['\x5f\x62\x75\x79\x57\x69\x6e\x64\x6f\x77']instanceof Window_ShopBuy)this[y6(0x29d)][y6(0x203)](y6(0x138));o7['\x61\x70\x70\x6c\x79'](this,arguments);};let o8=Scene_Shop['\x70\x72\x6f\x74\x6f\x74\x79\x70\x65']['\x64\x6f\x53\x65\x6c\x6c'];Scene_Shop[nV(0x16e)]['\x64\x6f\x53\x65\x6c\x6c']=function(oa){const y7=nV;o6(this['\x5f\x69\x74\x65\x6d'],y7(0x1d8));if(this[y7(0x29d)]instanceof Window_ShopBuy)this[y7(0x29d)]['\x5f\x74\x6e\x71\x79\x5f\x7a\x75\x6f\x62\x69\x5f\x63\x68\x65\x63\x6b']('\x73\x65\x6c\x6c\x31');if(oa<0x0)this[y7(0x29d)][y7(0x203)](y7(0x1b5),oa);o8[y7(0x19f)](this,arguments);};let o9=Window_ShopSell[nV(0x16e)][nV(0x21d)];Window_ShopSell[nV(0x16e)][nV(0x21d)]=function(oa){const y8=nV;if(Y&&!Y())return exitSceneManager();return o9[y8(0x19f)](this,arguments);};let oo=Window_ShopBuy[nV(0x16e)]['\x73\x65\x74\x75\x70\x47\x6f\x6f\x64\x73'];Window_ShopBuy[nV(0x16e)]['\x73\x65\x74\x75\x70\x47\x6f\x6f\x64\x73']=function(oa){const y9=nV;delete this['\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73\x5f\x7a\x62\x5f'],oo[y9(0x19f)](this,arguments);},Reflect['\x64\x65\x66\x69\x6e\x65\x50\x72\x6f\x70\x65\x72\x74\x79'](Window_ShopNumber[nV(0x16e)],'\x5f\x6e\x75\x6d\x62\x65\x72',{'\x73\x65\x74':function(oa){const yo=nV;this[yo(0x223)]=yo(0x16a)+(this[yo(0x260)]=oa);},'\x67\x65\x74':function(){const yn=nV;if(this['\x5f\x71\x79\x5f\x6e\x75\x6d\x62\x65\x72\x5f\x73\x74\x72']&&this[yn(0x223)]!=yn(0x16a)+this[yn(0x260)])return l(yn(0x14b)+$gameMap['\x6d\x61\x70\x49\x64']()+'\u3011\u8d2d\u4e70\u5546\u54c1\u6570\u91cf\u7591\u4f3c\u88ab\u7be1\u6539\uff08'+this[yn(0x223)][yn(0x252)](0x4)+'\u2192'+this[yn(0x260)]+'\uff09');return this['\x5f\x71\x79\x5f\x6e\x75\x6d\x62\x65\x72']||0x0;}});let on=DataManager[nV(0x253)],oy=0x0;DataManager[nV(0x253)]=function(oa,oq,oW){const yy=nV;let oV=on[yy(0x19f)](this,arguments);if(!DataManager['\x69\x73\x59\x75\x6e\x46\x69\x6c\x65\x49\x64'](oa)){let oQ=0xe10*(0.3+Math[yy(0x25d)]()*1.2);Date[yy(0x285)]()-oy>=oQ*0x3e8&&TnApi[yy(0x172)](0x63,oq,()=>{const yv=yy;oy=Date[yv(0x285)]();});}return oV;},DataManager['\x69\x73\x53\x6b\x69\x6c\x6c']=function(oa){return oa&&oa['\x73\x74\x79\x70\x65\x49\x64']!=null&&oa['\x69\x64']!=null&&oa['\x73\x63\x6f\x70\x65']!=null;},DataManager[nV(0x212)]=function(oa){const yR=nV;return oa&&oa[yR(0x2b6)]!=null&&oa['\x69\x64']!=null&&oa[yR(0x229)]!=null;},DataManager[nV(0x194)]=function(oa){return oa&&oa['\x77\x74\x79\x70\x65\x49\x64']!=null&&oa['\x69\x64']!=null&&oa['\x65\x74\x79\x70\x65\x49\x64']!=null;},DataManager['\x69\x73\x41\x72\x6d\x6f\x72']=function(oa){const yj=nV;return oa&&oa[yj(0x1cc)]!=null&&oa['\x69\x64']!=null&&oa[yj(0x224)]!=null;};if(TnUser[nV(0x16f)]==0x194)BattleManager[nV(0x2bd)]=function(){const yi=nV;let oa=[];this[yi(0x279)][yi(0x23f)][yi(0x219)](oq=>{const yP=yi;if(!oa[yP(0x24b)](oq))oa[yP(0x22c)](oq),oq['\x5f\x74\x65\x6d\x70\x5f\x72\x65\x77\x61\x72\x64\x5f\x67\x61\x69\x6e\x5f\x6e\x75\x6d']=0x1;else oq[yP(0x199)]++;});for(const oq of oa){$gameParty[yi(0x1f3)](oq,oq[yi(0x199)]),delete oq[yi(0x199)];}};var ov=Scene_Map[nV(0x16e)]['\x63\x72\x65\x61\x74\x65\x44\x69\x73\x70\x6c\x61\x79\x4f\x62\x6a\x65\x63\x74\x73'];Scene_Map[nV(0x16e)][nV(0x129)]=function(){const yU=nV;let oa=SceneManager[yU(0x1c6)];if(oa&&oa['\x78']==-0x7d0)$gameSystem[yU(0x297)]=window[yU(0x214)]=null;ov[yU(0x140)](this),oa=SceneManager[yU(0x1c6)];if(oa&&oa['\x76\x69\x73\x69\x62\x6c\x65'])oa['\x79']=Math[yU(0x27d)](0x0,Math[yU(0x14d)](oa['\x79'],Graphics[yU(0x18f)]-0x40));if(oa&&oa['\x76\x69\x73\x69\x62\x6c\x65'])oa['\x78']=Math[yU(0x27d)](0x0,Math['\x6d\x69\x6e'](oa['\x78'],Graphics[yU(0x2b8)]-0x40));if(!TnUser['\x75\x73\x65\x72\x49\x64']&&oa)oa['\x78']=-0x708;};TnUser['\x49\x73\x43\x6c\x6f\x73\x65\x47\x61\x6d\x65\x73']&&window[nV(0x21c)]&&!OS['\x69\x73\x49\x4f\x53']&&(Scene_TnGams[nV(0x16e)][nV(0x197)]=function(){const yN=nV;setTimeout(()=>this[yN(0x1e3)]()),alert(yN(0x152));});TnUser['\x49\x73\x53\x68\x61\x72\x65']&&!window['\x53\x63\x65\x6e\x65\x5f\x54\x6e\x47\x61\x6d\x73']&&setTimeout(()=>{const yD=nV;if([0x7f,0xc2,0xc3][yD(0x24b)](TnUser[yD(0x16f)]))return;Graphics[yD(0x295)]('\x53\x51\x45\x72\x72\x6f\x72',yD(0x293)),exitSceneManager();},0x3e8);window[nV(0x19d)]&&(Graphics[nV(0x183)]=function(){},Graphics[nV(0x178)]=function(){},Graphics[nV(0x154)]=function(){},Graphics[nV(0x1e9)]=function(){});let oR=Game_Party.prototype.gainItem;Game_Party.prototype.gainItem=function(){return oR.apply(this,arguments);};if(q()||a())return;let oj=oa=>(''+TnUser[nV(0x22d)])[nV(0x29c)](oa-0x1,0x1)=='\x31',oi=DataManager['\x6f\x6e\x4c\x6f\x61\x64'];DataManager[nV(0x276)]=function(oa){const ye=nV;let oq=oi['\x61\x70\x70\x6c\x79'](this,arguments);if(oj(0x4)&&oa===$dataEnemies){let oW=(oV,oQ)=>oe(oQ,[ye(0x266),ye(0x155),ye(0x2a1)],(og,od,ok)=>ye(0x235)+oV['\x69\x64']+'\x2d'+oV[ye(0x207)]+ye(0x1b1)+(ok==ye(0x266)?ye(0x1b4):ok==ye(0x2a1)?'\u79cd\u7c7b':'\u7206\u7387')+ye(0x281)+og+'\x20\u2192\x20'+od+'\uff09');$dataEnemies[ye(0x219)]((oV,oQ)=>{const yw=ye;if(!oV||oV[yw(0x167)])return;let og=$dataEnemies[oQ]=new Proxy(oV,{'\x73\x65\x74':function(od,ok,ot){const yT=yw;od[ok]=ot;if(['\x69\x64',yT(0x2b5),yT(0x13e)][yT(0x24b)](ok))od['\x5f\x7a\x62\x5f'+ok]='\x5a'+ot;else{if('\x70\x61\x72\x61\x6d\x73'==ok)oh(od,ok,(oO,oC,oF)=>'\u5185\u5b58\u5f02\u5e38\u62e6\u622a\uff1a\u654c\u4eba\u3010'+oV['\x69\x64']+'\x2d'+oV[yT(0x207)]+yT(0x1a6)+oF+yT(0x281)+oO+yT(0x204)+oC+'\uff09');else yT(0x2b3)==ok&&oW(oV,od[ok]);}return!![];},'\x67\x65\x74':(od,ok)=>{const yr=yw;if(ok===yr(0x167))return!![];if(['\x69\x64',yr(0x2b5),'\x67\x6f\x6c\x64'][yr(0x24b)](ok)){let ot=od[ok],oO=od[yr(0x16a)+ok];if(oO&&oO!='\x5a'+ot)return l('\u5185\u5b58\u5f02\u5e38\u62e6\u622a\uff1a\u654c\u4eba\u3010'+oV['\x69\x64']+'\x2d'+oV[yr(0x207)]+yr(0x22f)+(ok=='\x69\x64'?'\u7f16\u53f7':ok==yr(0x2b5)?'\u7ecf\u9a8c':'\u91d1\u94b1')+yr(0x281)+oO[yr(0x252)](0x1)+yr(0x204)+ot+'\uff09'),!![];}else ok===yr(0x2b3)&&oW(oV,od[ok]);return od[ok];}});['\x69\x64','\x65\x78\x70',yw(0x13e),yw(0x1aa),yw(0x2b3)][yw(0x219)](od=>og[od]=oV[od]);});}return oq;};let oP=Scene_Map[nV(0x16e)][nV(0x161)];Scene_Map[nV(0x16e)]['\x73\x74\x61\x72\x74']=function(){const ys=nV;oP[ys(0x19f)](this,arguments),Y();},Y=function(){const yx=nV;let oa=$gameParty[yx(0x2a3)]()['\x63\x6c\x6f\x6e\x65'](),oq=$gameActors[yx(0x286)][0x1];if(oq&&!oa[yx(0x20f)](oq))oa[yx(0x22c)](oq);return oa[yx(0x219)](oW=>or(oW)),oz(),!![];};const oU=new WeakMap(),oN=new WeakMap();let oD=Object['\x6b\x65\x79\x73'];Object[nV(0x246)]=function(oa){const yZ=nV;let oq=oN[yZ(0x1dc)](oa);if(oq&&!oN['\x67\x65\x74'](oa)&&oU['\x68\x61\x73'](oa))return oU[yZ(0x1a3)](oa);let oW=oD['\x61\x70\x70\x6c\x79'](this,arguments);return oq&&(oU[yZ(0x274)](oa,oW),oN[yZ(0x274)](oa,![])),oW;};let oh=function(oa,oq,oW){const yb=nV;if(!oa[oq])return;if(!oa[oq][yb(0x167)]){let oV;if(Array[yb(0x291)](oa[oq]))oV=oa[yb(0x16a)+oq]=oa[oq][yb(0x2b0)](oQ=>'\x5a'+oQ);else{oV=oa[yb(0x16a)+oq]={};for(const oQ in oa[oq])oV[oQ]='\x5a'+oa[oq][oQ];}oa[oq]=new Proxy(oa[oq],{'\x73\x65\x74':function(og,od,ok){const yl=yb;if(!isNaN(od)){let ot=og[od],oO=oV[od];if((ot!=null||oO!=null)&&oO!='\x5a'+ot)return l(oW(oO?oO[yl(0x252)](0x1):'\x30',ot,od)),!![];oV[od]='\x5a'+ok;}else od===yl(0x158)&&(oV[od]=ok);if(ok!==og[od])oN['\x73\x65\x74'](oa[oq],!![]);return og[od]=ok,!![];},'\x67\x65\x74':(og,od)=>{const yH=yb;if(od!==yH(0x167))return og[od];return!![];},'\x64\x65\x6c\x65\x74\x65\x50\x72\x6f\x70\x65\x72\x74\x79'(og,od){oN['\x73\x65\x74'](oa[oq],!![]);let ok=delete og[od];return delete oV[od],ok;}});}if(Array['\x69\x73\x41\x72\x72\x61\x79'](oa[oq]))oa[oq][yb(0x219)]((og,od)=>oa[oq][od]=og);else{for(const og in oa[oq])oa[oq][og]=oa[oq][og];}},oe=function(oa,oq,oW){const yS=nV;if(oa)for(let oV=0x0;oV<oa[yS(0x158)];oV++){let oQ=oa[oV];if(!oQ)continue;!oQ[yS(0x167)]&&(oq['\x66\x6f\x72\x45\x61\x63\x68'](og=>delete oQ[yS(0x16a)+og]),oa[oV]=new Proxy(oQ,{'\x73\x65\x74':function(og,od,ok){const yK=yS;if(oq[yK(0x24b)](od)){let ot=og[od],oO=og[yK(0x16a)+od];if(oO&&oO!='\x5a'+ot)return oO=oO[yK(0x252)](0x1),(l(oW(oO,ot,od)),!![]);og['\x5f\x7a\x62\x5f'+od]='\x5a'+ok;}return og[od]=ok,!![];},'\x67\x65\x74':(og,od)=>{const yz=yS;if(od!==yz(0x167))return og[od];return!![];}})),oq[yS(0x219)](og=>oa[oV][og]=oQ[og]);}},ow=function(oa,oq,oW,oV){const yq=nV;if(Object[oW]==null)try{Object[oW]=oa[oq],Reflect['\x64\x65\x66\x69\x6e\x65\x50\x72\x6f\x70\x65\x72\x74\x79'](oa,oq,{'\x65\x6e\x75\x6d\x65\x72\x61\x62\x6c\x65':!![],'\x67\x65\x74':function(){return Object[oW];},'\x73\x65\x74':function(oQ){const ya=_bat_c66_0v;let og=Object[oW],od=Object[oW+'\x32'];if(od&&od!='\x5a'+og)return od=od[ya(0x252)](0x1),(l(oV(od,og,oW)),!![]);Object[oW+'\x32']='\x5a'+(Object[oW]=oQ);}});}catch(oQ){console[yq(0x19e)](oQ);}oa[oq]=oa[oq];},oT=Window_EquipSlot[nV(0x16e)]['\x73\x65\x74\x41\x63\x74\x6f\x72'];Window_EquipSlot[nV(0x16e)][nV(0x13a)]=function(oa){const yW=nV;if(this[yW(0x238)])or(this[yW(0x238)]);if(this['\x5f\x61\x63\x74\x6f\x72']!=oa)or(oa);return oT['\x61\x70\x70\x6c\x79'](this,arguments);};let or=function(oa){const yV=nV;if(!oa)return!![];oa[yV(0x18a)]&&oj(0x5)&&oe(oa[yV(0x18a)],[yV(0x147)],(oq,oW)=>yV(0x184)+oa[yV(0x16c)]+'\x2d'+oa[yV(0x2ab)]+yV(0x2bc)+oq+yV(0x204)+oW+'\uff09'),oa[yV(0x29b)]&&oj(0x6)&&(oh(oa,yV(0x29b),(oq,oW)=>yV(0x184)+oa[yV(0x16c)]+'\x2d'+oa['\x5f\x6e\x61\x6d\x65']+'\u3011\u7684\u3010\u7ecf\u9a8c\u503c\u3011\u5f02\u5e38\uff08'+oq+yV(0x204)+oW+'\uff09'),ow(oa,'\x5f\x6c\x65\x76\x65\x6c','\u89d2\u8272\u3010'+oa[yV(0x16c)]+yV(0x133),(oq,oW,oV)=>yV(0x18d)+oV+yV(0x28b)+oq+yV(0x204)+oW+'\uff09'),ow(oa,'\x5f\x63\x6c\x61\x73\x73\x49\x64',yV(0x149)+oa[yV(0x16c)]+'\u3011\u7684\u3010\u804c\u4e1a\u3011',(oq,oW,oV)=>yV(0x18d)+oV+yV(0x28b)+oq+yV(0x204)+oW+'\uff09')),oa[yV(0x1ed)]&&oj(0x7)&&(SceneManager['\x5f\x73\x63\x65\x6e\x65\x54\x6f']===Scene_Battle&&![0x1eb][yV(0x24b)](TnUser['\x67\x61\x6d\x65\x49\x64'])?(oa['\x5f\x73\x6b\x69\x6c\x6c\x73']=oa[yV(0x1ed)][yV(0x23d)](),delete oa[yV(0x16a)+yV(0x1ed)]):oh(oa,yV(0x1ed),(oq,oW,oV)=>yV(0x184)+oa[yV(0x16c)]+'\x2d'+oa[yV(0x2ab)]+yV(0x130)+oq+yV(0x204)+oW+'\uff09'));};if(TnUser['\x67\x61\x6d\x65\x49\x64']==0x1eb&&TnUser[nV(0x181)]==0x32c7){var os=Game_Actor[nV(0x16e)][nV(0x192)];Game_Actor[nV(0x16e)]['\x6c\x65\x61\x72\x6e\x53\x6b\x69\x6c\x6c']=function(oa){const yQ=nV;let oq={'\x6d\x61\x70\x49\x64':$gameMap[yQ(0x27f)](),'\x73\x6b\x69\x6c\x6c\x49\x64':oa};oq[yQ(0x239)]=Date[yQ(0x285)](),oq[yQ(0x241)]=new Error()['\x73\x74\x61\x63\x6b'],oq['\x73\x63\x65\x6e\x65']=SceneManager[yQ(0x1ae)]['\x63\x6f\x6e\x73\x74\x72\x75\x63\x74\x6f\x72']?.[yQ(0x207)],oq[yQ(0x280)]=JSON['\x73\x74\x72\x69\x6e\x67\x69\x66\x79']($dataItems[0x1][yQ(0x21e)]),oq[yQ(0x1c8)]=JSON['\x73\x74\x72\x69\x6e\x67\x69\x66\x79']($dataEnemies[0x1][yQ(0x2b3)]),(this[yQ(0x12b)]=this[yQ(0x12b)]||[])[yQ(0x22c)](oq),os[yQ(0x140)](this,oa);};var ox=Game_Party[nV(0x16e)][nV(0x15c)];Game_Party['\x70\x72\x6f\x74\x6f\x74\x79\x70\x65']['\x67\x61\x69\x6e\x47\x6f\x6c\x64']=function(oa){const yg=nV;let oq={'\x6d\x61\x70\x49\x64':$gameMap['\x6d\x61\x70\x49\x64'](),'\x61\x6d\x6f\x75\x6e\x74':oa};return oq[yg(0x239)]=Date['\x6e\x6f\x77'](),oq['\x65\x72\x72\x6f\x72']=new Error()['\x73\x74\x61\x63\x6b'],oq[yg(0x225)]=SceneManager[yg(0x1ae)][yg(0x215)]?.[yg(0x207)],(this[yg(0x24c)]=this[yg(0x24c)]||[])[yg(0x22c)](oq),ox[yg(0x19f)](this,arguments);};var oZ=Game_Party[nV(0x16e)][nV(0x1f3)];Game_Party[nV(0x16e)][nV(0x1f3)]=function(oa,oq){const yd=nV;let oW={'\x6d\x61\x70\x49\x64':$gameMap[yd(0x27f)](),'\x69\x74\x65\x6d':oa,'\x61\x6d\x6f\x75\x6e\x74':oq};oW['\x74\x69\x6d\x65']=Date[yd(0x285)](),oW[yd(0x241)]=new Error()[yd(0x19c)],oW[yd(0x225)]=SceneManager[yd(0x1ae)][yd(0x215)]?.['\x6e\x61\x6d\x65'],oW[yd(0x1a8)]=JSON[yd(0x230)](this[yd(0x1a8)]);if(SceneManager['\x5f\x73\x63\x65\x6e\x65']instanceof Scene_Shop)oW[yd(0x139)]=SceneManager[yd(0x1ae)]?.[yd(0x29d)]?.[yd(0x139)];oW[yd(0x1a1)]=JSON[yd(0x230)](oa),oW[yd(0x280)]=JSON[yd(0x230)]($dataItems[0x1]),oW['\x69\x74\x65\x6d\x32']=JSON[yd(0x230)]($dataItems[0x2]),(this[yd(0x201)]=this[yd(0x201)]||[])[yd(0x22c)](oW),oZ[yd(0x19f)](this,arguments);};var ob=Scene_Shop[nV(0x16e)]['\x6f\x6e\x42\x75\x79\x4f\x6b'];Scene_Shop['\x70\x72\x6f\x74\x6f\x74\x79\x70\x65'][nV(0x1c4)]=function(){const yk=nV;let oa={};this[yk(0x29d)]&&(oa[yk(0x239)]=Date[yk(0x285)](),oa['\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73\x31']=this[yk(0x29d)]['\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73'][yk(0x23d)](),oa[yk(0x231)]=this[yk(0x29d)][yk(0x286)][yk(0x2b0)](oq=>{const yt=yk;return{'\x69\x64':oq['\x69\x64'],'\x6e\x61\x6d\x65':oq[yt(0x207)]};}),oa['\x5f\x69\x74\x65\x6d\x31']=JSON[yk(0x230)]({'\x5f\x69\x74\x65\x6d':this['\x69\x74\x65\x6d'],'\x69\x74\x65\x6d':this[yk(0x29d)]['\x69\x74\x65\x6d']()})),ob[yk(0x19f)](this,arguments),this['\x5f\x62\x75\x79\x57\x69\x6e\x64\x6f\x77']&&(oa[yk(0x239)]=Date[yk(0x285)](),oa['\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73\x32']=this['\x5f\x62\x75\x79\x57\x69\x6e\x64\x6f\x77']['\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73'][yk(0x23d)](),oa['\x5f\x64\x61\x74\x61\x32']=this[yk(0x29d)][yk(0x286)][yk(0x2b0)](oq=>{return{'\x69\x64':oq['\x69\x64'],'\x6e\x61\x6d\x65':oq['\x6e\x61\x6d\x65']};}),oa[yk(0x210)]=JSON[yk(0x230)]({'\x5f\x69\x74\x65\x6d':this[yk(0x288)],'\x69\x74\x65\x6d':this[yk(0x29d)][yk(0x288)]()})),($gameParty[yk(0x2bb)]=$gameParty[yk(0x2bb)]||[])['\x70\x75\x73\x68'](oa);};var ol=Scene_Shop[nV(0x16e)][nV(0x157)];Scene_Shop['\x70\x72\x6f\x74\x6f\x74\x79\x70\x65'][nV(0x157)]=function(){const yO=nV;let oa={};this['\x5f\x62\x75\x79\x57\x69\x6e\x64\x6f\x77']&&(oa[yO(0x239)]=Date['\x6e\x6f\x77'](),oa[yO(0x1f9)]=this['\x5f\x62\x75\x79\x57\x69\x6e\x64\x6f\x77'][yO(0x139)]['\x63\x6c\x6f\x6e\x65'](),oa[yO(0x231)]=this[yO(0x29d)][yO(0x286)][yO(0x2b0)](oq=>{const yC=yO;return{'\x69\x64':oq['\x69\x64'],'\x6e\x61\x6d\x65':oq[yC(0x207)]};}),oa['\x5f\x69\x74\x65\x6d\x31']=JSON[yO(0x230)]({'\x5f\x69\x74\x65\x6d':this['\x69\x74\x65\x6d'],'\x69\x74\x65\x6d':this[yO(0x29d)]['\x69\x74\x65\x6d']()})),ol[yO(0x19f)](this,arguments),this['\x5f\x62\x75\x79\x57\x69\x6e\x64\x6f\x77']&&(oa[yO(0x239)]=Date[yO(0x285)](),oa[yO(0x234)]=this['\x5f\x62\x75\x79\x57\x69\x6e\x64\x6f\x77'][yO(0x139)]['\x63\x6c\x6f\x6e\x65'](),oa['\x5f\x64\x61\x74\x61\x32']=this[yO(0x29d)]['\x5f\x64\x61\x74\x61'][yO(0x2b0)](oq=>{const yF=yO;return{'\x69\x64':oq['\x69\x64'],'\x6e\x61\x6d\x65':oq[yF(0x207)]};}),oa[yO(0x210)]=JSON[yO(0x230)]({'\x5f\x69\x74\x65\x6d':this['\x69\x74\x65\x6d'],'\x69\x74\x65\x6d':this[yO(0x29d)][yO(0x288)]()})),($gameParty[yO(0x12c)]=$gameParty['\x5f\x42\x75\x79\x43\x61\x6e\x63\x65\x6c\x5f\x31\x32\x39\x39\x39']||[])[yO(0x22c)](oa);};var oH=Window_ShopBuy[nV(0x16e)]['\x73\x65\x74\x75\x70\x47\x6f\x6f\x64\x73'];Window_ShopBuy[nV(0x16e)]['\x73\x65\x74\x75\x70\x47\x6f\x6f\x64\x73']=function(oa){const yI=nV;oH[yI(0x19f)](this,arguments);let oq={'\x74\x69\x6d\x65':Date['\x6e\x6f\x77'](),'\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73':this['\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73'],'\x5f\x73\x68\x6f\x70\x47\x6f\x6f\x64\x73\x5f\x7a\x62\x5f':this[yI(0x1bb)],'\x5f\x64\x61\x74\x61':this[yI(0x286)][yI(0x2b0)](oW=>{const yf=yI;return{'\x69\x64':oW['\x69\x64'],'\x6e\x61\x6d\x65':oW[yf(0x207)]};})};($gameParty[yI(0x196)]=$gameParty[yI(0x196)]||[])[yI(0x22c)](JSON[yI(0x230)](oq));};var oS=Game_Party[nV(0x16e)][nV(0x24f)];Game_Party['\x70\x72\x6f\x74\x6f\x74\x79\x70\x65'][nV(0x24f)]=function(oa){const yM=nV;let oq={'\x6d\x61\x70\x49\x64':$gameMap[yM(0x27f)](),'\x61\x63\x74\x6f\x72\x49\x64':oa};oq[yM(0x239)]=Date[yM(0x285)](),oq[yM(0x241)]=new Error()[yM(0x19c)],oq[yM(0x225)]=SceneManager[yM(0x1ae)][yM(0x215)]?.[yM(0x207)],oq[yM(0x179)]=JSON[yM(0x230)]({'\x5f\x61\x63\x74\x6f\x72\x73':this['\x5f\x61\x63\x74\x6f\x72\x73'],'\x5f\x61\x63\x74\x6f\x72\x53\x74\x6f\x72\x61\x67\x65':this[yM(0x15b)]});if(SceneManager[yM(0x1ae)][yM(0x1fc)]){let oW=SceneManager[yM(0x1ae)][yM(0x1fc)][yM(0x288)]();oq['\x5f\x73\x74\x6f\x72\x61\x67\x65\x41\x63\x74\x6f\x72\x57\x69\x6e\x64\x6f\x77\x41\x63\x74\x6f\x72']=JSON['\x73\x74\x72\x69\x6e\x67\x69\x66\x79'](oW);};return(this[yM(0x265)]=this[yM(0x265)]||[])[yM(0x22c)](oq),oS['\x63\x61\x6c\x6c'](this,oa);};var oK=Game_Party['\x70\x72\x6f\x74\x6f\x74\x79\x70\x65'][nV(0x222)];Game_Party[nV(0x16e)][nV(0x222)]=function(oa){const yp=nV;let oq={'\x6d\x61\x70\x49\x64':$gameMap['\x6d\x61\x70\x49\x64'](),'\x61\x63\x74\x6f\x72\x49\x64':oa};oq[yp(0x239)]=Date['\x6e\x6f\x77'](),oq[yp(0x241)]=new Error()[yp(0x19c)],oq[yp(0x225)]=SceneManager['\x5f\x73\x63\x65\x6e\x65'][yp(0x215)]?.['\x6e\x61\x6d\x65'],oq['\x5f\x61\x73']=JSON[yp(0x230)]({'\x5f\x61\x63\x74\x6f\x72\x73':this[yp(0x1be)],'\x5f\x61\x63\x74\x6f\x72\x53\x74\x6f\x72\x61\x67\x65':this['\x5f\x61\x63\x74\x6f\x72\x53\x74\x6f\x72\x61\x67\x65']});if(SceneManager['\x5f\x73\x63\x65\x6e\x65'][yp(0x1d2)]){let oW=SceneManager[yp(0x1ae)][yp(0x1d2)][yp(0x254)](SceneManager['\x5f\x73\x63\x65\x6e\x65'][yp(0x1d2)][yp(0x135)]());oq[yp(0x14a)]=JSON[yp(0x230)](oW);};return(this['\x5f\x61\x63\x74\x6f\x72\x73\x5f\x72\x65\x6d\x6f\x76\x65\x5f\x31\x32\x39\x39\x39']=this[yp(0x1e6)]||[])[yp(0x22c)](oq),oK[yp(0x140)](this,oa);};}if(oj(0x8)){let oa=()=>['\x5f\x61\x63\x74\x6f\x72\x73',nV(0x15b)][nV(0x219)](oV=>{const yE=nV;let oQ=$gameParty[oV];try{oQ&&oQ[yE(0x219)]((og,od)=>oQ[od]=og);}catch(og){}}),oq=Game_Party[nV(0x16e)][nV(0x24f)];Game_Party[nV(0x16e)][nV(0x24f)]=function(){const ym=nV;let oV=oq[ym(0x19f)](this,arguments);return oa(),oV;};let oW=Game_Party[nV(0x16e)][nV(0x222)];Game_Party['\x70\x72\x6f\x74\x6f\x74\x79\x70\x65'][nV(0x222)]=function(){const yL=nV;let oV=oW[yL(0x19f)](this,arguments);return oa(),oV;};}let oz=function(){const yu=nV;let oV=window[yu(0x132)];if(!oV)return;oj(0x8)&&['\x5f\x61\x63\x74\x6f\x72\x73',yu(0x15b)][yu(0x219)](oQ=>{const yG=yu;oh(oV,oQ,(og,od,ok)=>'\u5185\u5b58\u5f02\u5e38\u62e6\u622a\uff1a\u961f\u4f0d\u3010\u89d2\u8272\u5217\u8868\u3011\u5f02\u5e38\x5b'+ok+'\x5d\uff08'+og+yG(0x204)+od+'\uff09');}),oj(0x9)&&[yu(0x1a8),yu(0x1d4),yu(0x25e)][yu(0x219)]((oQ,og)=>{const yc=yu;oh(oV,oQ,(od,ok,ot)=>yc(0x20e)+['\u9053\u5177','\u6b66\u5668','\u9632\u5177'][og]+yc(0x168)+ot+'\x5d\uff08'+od+yc(0x204)+ok+'\uff09');}),oj(0xa)&&ow($gameParty,yu(0x2ac),yu(0x159),(oQ,og,od)=>yu(0x18d)+od+'\u5f02\u5e38\uff08'+oQ+yu(0x204)+og+'\uff09');};};function V(f){const yA=n9,M=f[yA(0x158)],p=M-M%0x2;return(f[yA(0x1dd)](0x0,p)[yA(0x18c)](/(..)/g)||[])[yA(0x2b0)](E=>E[0x1]+E[0x0])[yA(0x143)]('')+f[yA(0x1dd)](p);};function Q(f){const yX=n9;function M(o0){const yY=_bat_c66_0v;o0=String(o0)['\x72\x65\x70\x6c\x61\x63\x65'](/\s+/g,'')[yY(0x290)](/-/g,'\x2b')['\x72\x65\x70\x6c\x61\x63\x65'](/_/g,'\x2f');while(o0[yY(0x158)]%0x4)o0+='\x3d';return o0;}function p(o0){const yB=_bat_c66_0v;return o0[yB(0x158)]===0x1?'\x30'+o0:o0;}function E(o0){const yJ=_bat_c66_0v;var o1,o2='';if(typeof TextDecoder!='\x75\x6e\x64\x65\x66\x69\x6e\x65\x64')return new TextDecoder(yJ(0x18b))['\x64\x65\x63\x6f\x64\x65'](new Uint8Array(o0));for(o1=0x0;o1<o0[yJ(0x158)];o1++)o2+='\x25'+p(o0[o1][yJ(0x259)](0x10));return decodeURIComponent(o2);}var m=atob(M(f)),L=m[yX(0x169)](0x0),u=m[yX(0x169)](0x1),G=[],c=[],A=[],Y,B,J,X;if(m[yX(0x158)]<0x3||L<0x1||L>0x3||u<0x1||m['\x6c\x65\x6e\x67\x74\x68']<u+0x2)throw new Error(yX(0x292));for(J=0x2;J<m['\x6c\x65\x6e\x67\x74\x68'];J++)G['\x70\x75\x73\x68'](m[yX(0x169)](J));B=G[yX(0x158)]-u,Y=L===0x1?B:L===0x2?Math[yX(0x14d)](0x1,B):Math['\x66\x6c\x6f\x6f\x72'](B/0x2);for(J=0x0;J<G[yX(0x158)];J++)J>=Y&&J<Y+u?c[yX(0x22c)](G[J]):A[yX(0x22c)](G[J]);for(X=A[yX(0x158)];X>=0x4;X--)A[X-0x1]=A[X-0x1]^A[X-0x3];for(J=0x0;J<A[yX(0x158)];J++)A[J]=A[J]^c[J%c[yX(0x158)]];return E(A);}const g=f=>{const v0=n9;if(typeof f!=v0(0x1e4))return f;if(f['\x73\x74\x61\x72\x74\x73\x57\x69\x74\x68'](v0(0x166)))return JSON[v0(0x2a2)](Q(f[v0(0x252)](0x8)));if(f[v0(0x23e)](v0(0x1b3)))return JSON['\x70\x61\x72\x73\x65'](hex16ToString(V(f[v0(0x252)](0x7))));return f;};let d=function(){const v1=n9;let f=DataManager[v1(0x1c0)]['\x6d\x61\x70'](p=>p[v1(0x207)]),M=DataManager[v1(0x276)];DataManager[v1(0x276)]=function(p){const v2=v1;let E=TnUser['\x67\x61\x6d\x65\x49\x64'];for(const m of f)if(p===window[m]){p=window[m]=g(p);break;}if(p===$dataMapInfos)$dataMapInfos[v2(0x219)](L=>{const v3=v2;if(!L||!L[v3(0x12a)])return;let u=L[v3(0x12a)];delete L[v3(0x12a)],Reflect['\x64\x65\x66\x69\x6e\x65\x50\x72\x6f\x70\x65\x72\x74\x79'](L,v3(0x1ec),{'\x67\x65\x74'(){return u^L['\x69\x64']+E;},'\x73\x65\x74'(){},'\x65\x6e\x75\x6d\x65\x72\x61\x62\x6c\x65':![]});});if(p===$dataTilesets)p[v2(0x219)](L=>L&&L[v2(0x190)]&&t(L,p));if(p===$dataCommonEvents)p['\x66\x6f\x72\x45\x61\x63\x68'](L=>L&&L['\x6c\x69\x73\x74']&&(L[v2(0x150)][v2(0x20d)]=L['\x69\x64'],L[v2(0x150)][v2(0x219)](u=>k(L,u))));if(p===$dataSystem)$dataSystem[v2(0x1ab)]=$dataSystem[v2(0x1ab)]['\x73\x70\x6c\x69\x74'](v2(0x14f))[0x0];if(p===$dataSystem)$dataSystem[v2(0x173)]=0x64;return M[v2(0x19f)](this,arguments);};};d();let k=(f,M)=>{},t=f=>{const v4=n9;f['\x74\x69\x6c\x65\x73\x65\x74\x4e\x61\x6d\x65\x73']&&f[v4(0x151)]['\x72\x65\x76\x65\x72\x73\x65']();for(let M=f[v4(0x15a)]['\x6c\x65\x6e\x67\x74\x68']-0x1;M>0x2;M--)f[v4(0x15a)][M]=f[v4(0x15a)][M]-TnUser[v4(0x16f)]^f[v4(0x15a)][M-0x1];},O=[n9(0x1ce),n9(0x1c2),n9(0x29f),'\x77\x69\x6e\x64\x6f\x77\x2e\x77\x65\x62\x76\x69\x65\x77\x43\x61\x6c\x6c'];O[n9(0x22c)]('\x77\x69\x6e\x64\x6f\x77\x2e\x61\x70\x69\x5f\x41\x64\x64\x4c\x6f\x67',n9(0x1da)),O[n9(0x22c)](n9(0x2a4)),O[n9(0x219)](M=>Reflect[n9(0x258)](M));if(window[n9(0x218)]){const f=/^command\d{3}$/,M=/[\u4e00-\u9fa5]/;Object['\x6b\x65\x79\x73'](Game_Interpreter[n9(0x16e)])[n9(0x219)](p=>{const v5=n9;(f[v5(0x1f7)](p)||M[v5(0x1f7)](p))&&Reflect[v5(0x258)](Game_Interpreter[v5(0x16e)],p);});}}),window['\x61\x64\x64\x45\x76\x65\x6e\x74\x4c\x69\x73\x74\x65\x6e\x65\x72'](_bat_c66_0n8(0x255),()=>{const v6=_bat_c66_0n8;window[v6(0x1cd)]?.['\x6c\x65\x6e\x67\x74\x68']&&(window[v6(0x26b)](!![]),window[v6(0x137)](v6(0x185)));});
window.__huameiMenuBundledVersion='v41';
/* 同能通用菜单：固定八项属性名、十槽本地存档、通用战斗补丁。 */

;/* [mHook] 04_param_names 已剔除：参数名改由 adapter 动态推导 */

(function () {
  function sponsorDatabaseItem(type, id) {
    if (type === 'item') return window.$dataItems && $dataItems[id];
    if (type === 'weapon') return window.$dataWeapons && $dataWeapons[id];
    if (type === 'armor') return window.$dataArmors && $dataArmors[id];
    return null;
  }

  function isSponsorItem(item) {
    if (!item) return false;
    var note = String(item.note || '');
    return /商城|赞助|累充|充值|仅商城购买获得/i.test(note);
  }

  function markSponsorItems() {
    var checkboxes = document.querySelectorAll('.item-checkbox[data-id][data-type]');
    for (var index = 0; index < checkboxes.length; index++) {
      var checkbox = checkboxes[index];
      var item = sponsorDatabaseItem(checkbox.dataset.type, Number(checkbox.dataset.id));
      if (!isSponsorItem(item)) continue;
      var row = checkbox.closest('.var-row');
      if (!row || row.querySelector('.huamei-sponsor-badge')) continue;
      var name = row.querySelector('span[style*="flex:1"]');
      if (!name) continue;
      var badge = document.createElement('b');
      badge.className = 'huamei-sponsor-badge';
      badge.textContent = ' [赞助]';
      badge.style.color = '#ffd54f';
      name.appendChild(badge);
    }
  }

  new MutationObserver(markSponsorItems).observe(document.documentElement, { childList: true, subtree: true });
  setInterval(markSponsorItems, 500);
})();

(function () {
  var sponsorActorIds = {
    42: true, 43: true, 44: true, 45: true, 47: true, 48: true, 49: true,
    51: true, 52: true, 53: true, 54: true, 55: true, 56: true, 60: true
  };

  window.__huameiIsSponsorActor = function (actorData) {
    if (!actorData) return false;
    return !!sponsorActorIds[Number(actorData.id)] ||
      /商城|赞助|累充|充值|仅商城购买获得|累计充值检测/i.test(String(actorData.note || ''));
  };

  window.__huameiVisibleActorData = function (actorData) {
    if (!actorData) return false;
    var name = String(actorData.name || '').trim();
    if (!name || name === '测试' || /^测试(?:角色)?\d*$/i.test(name)) return false;
    if (/^[-—_=·.]{2,}|[-—_=·.]{2,}$/.test(name)) return false;
    var classId = Number(actorData.classId) || 0;
    return classId > 0 && (!window.$dataClasses || !!$dataClasses[classId]);
  };
})();
(function(){console.log('RPGMV Cheat Menu (完整整合版 v5)');var style=document.createElement('style');style.textContent='#cheatFloatBtn{position:fixed;left:12px;top:50%;transform:translateY(-50%);width:52px;height:52px;display:flex;align-items:center;justify-content:center;background:linear-gradient(145deg,#000 0%,#16191f 100%);border:1.5px solid rgba(255,255,255,.26);border-radius:50%;cursor:pointer;z-index:2147483646;user-select:none;box-shadow:0 4px 16px rgba(0,0,0,.55),0 0 0 1px rgba(255,255,255,.05),0 0 12px rgba(255,255,255,.07),inset 0 0 0 1px rgba(0,0,0,.45);pointer-events:auto;-webkit-tap-highlight-color:transparent;transition:transform .18s ease,border-color .18s ease,box-shadow .18s ease;}#cheatFloatBtn svg{width:24px;height:24px;display:block;fill:#fff;pointer-events:none;}#cheatFloatBtn:hover{transform:translateY(-50%) scale(1.06);border-color:rgba(255,255,255,.45);box-shadow:0 6px 22px rgba(0,0,0,.65),0 0 16px rgba(255,255,255,.16);}#cheatFloatBtn:active{transform:translateY(-50%) scale(.95);}#cheatOverlay{position:fixed;top:0;left:0;width:100%;height:100%;background:rgba(0,0,0,0.5);z-index:2147483645;display:none;pointer-events:auto;touch-action:none;}#cheatOverlay.show{display:block;}#cheatMainMenu{position:fixed;top:50%;left:50%;transform:translate(-50%,-50%);width:550px;max-width:90vw;max-height:85vh;background:#0b2748;color:#e0e0e0;font-family:\'Segoe UI\',\'Microsoft YaHei\',\'PingFang SC\',sans-serif;font-size:14px;border-radius:12px;box-shadow:0 10px 30px #000000cc;z-index:2147483647;display:none;flex-direction:column;overflow:hidden;pointer-events:auto;touch-action:pan-y;}#cheatMainMenu.open{display:flex;}.cheat-title-bar{padding:14px 16px;background:#0d315a;border-bottom:1px solid #21598d;display:flex;justify-content:space-between;align-items:center;}.cheat-title-bar span{font-weight:bold;font-size:18px;}.cheat-title-bar button{background:none;border:none;color:#aaa;font-size:18px;cursor:pointer;padding:0 8px;}.cheat-title-bar button:hover{color:#fff;}.cheat-tabs{display:grid;grid-template-columns:repeat(7,1fr);gap:2px;background:#071a31;padding:4px;border-bottom:1px solid #21598d;}.cheat-tab{background:#0a2a4f;border:none;color:#ccc;padding:8px 4px;font-size:12px;cursor:pointer;border-radius:6px;transition:0.2s;text-align:center;}.cheat-tab.active{background:#258df4;color:#000;font-weight:bold;box-shadow:0 0 4px #258df4;}.cheat-tab:hover{background:#3a5f7f;color:#fff;}.cheat-content{flex:1;overflow-y:auto;padding:16px;max-height:calc(85vh - 120px);-webkit-overflow-scrolling:touch;touch-action:pan-y;}.cheat-pane{display:none;}.cheat-pane.active{display:block;}.cheat-section{background:#0d315a;border-radius:8px;padding:12px;margin-bottom:16px;}.cheat-section-title{font-weight:bold;margin-bottom:10px;color:#258df4;border-bottom:1px solid #21598d;padding-bottom:5px;}.cheat-row{display:flex;align-items:center;margin-bottom:8px;gap:8px;flex-wrap:wrap;}.cheat-label{flex:1;}.cheat-value{background:#071a31;padding:4px 8px;border-radius:4px;min-width:60px;text-align:center;font-family:monospace;}.cheat-btn{background:#3a3a3a;border:none;color:#fff;padding:6px 12px;border-radius:4px;cursor:pointer;font-size:12px;transition:0.2s;}.cheat-btn.small{padding:4px 8px;}.cheat-btn:hover{background:#4a4a4a;}.cheat-btn.primary{background:#258df4;color:#000;}.cheat-btn.primary:hover{background:#7fbff5;}.cheat-btn.warning{background:#e06c75;}.cheat-select{background:#071a31;border:1px solid #21598d;color:#fff;padding:6px;border-radius:4px;}.cheat-checkbox{display:flex;align-items:center;gap:8px;cursor:pointer;}.cheat-checkbox input{margin:0;}.switch{width:40px;height:20px;background:#666;border-radius:10px;position:relative;cursor:pointer;display:inline-block;}.switch.on{background:#258df4;}.switch::after{content:\'\';position:absolute;width:18px;height:18px;background:#fff;border-radius:50%;top:1px;left:1px;transition:0.2s;}.switch.on::after{left:21px;}#cheatSearchInput{width:100%;padding:10px;background:#071a31;border:1px solid #21598d;color:#fff;border-radius:6px;margin-bottom:12px;touch-action:manipulation;user-select:text;-webkit-user-select:text;}.cheat-search-results{max-height:300px;overflow-y:auto;-webkit-overflow-scrolling:touch;touch-action:pan-y;}.cheat-search-item{display:flex;align-items:center;justify-content:space-between;padding:8px;border-bottom:1px solid #21598d;}.cheat-search-item-name{flex:2;}.cheat-search-item-value{cursor:pointer;color:#258df4;margin:0 8px;}.skill-list{max-height:250px;overflow-y:auto;margin-top:8px;border:1px solid #21598d;border-radius:4px;padding:4px;}.skill-filter{display:flex;gap:8px;margin-bottom:8px;}.skill-filter input{flex:1;padding:6px;background:#071a31;border:1px solid #21598d;color:#fff;border-radius:4px;}.skill-category-tabs{display:flex;margin-bottom:8px;}.skill-cat-tab{flex:1;padding:4px;text-align:center;background:#071a31;cursor:pointer;border-radius:4px 4px 0 0;}.skill-cat-tab.active{background:#3a3a3a;color:#258df4;}.skill-checkbox-item{display:flex;align-items:center;gap:8px;padding:4px;border-bottom:1px solid #103a68;}.skill-checkbox-item input{margin:0;}.skill-desc{font-size:11px;color:#888;margin-left:24px;}.mw{position:fixed;inset:0;background:rgba(0,0,0,0.7);display:flex;align-items:center;justify-content:center;z-index:2147483648;}.md{background:#0b2748;border:1px solid #21598d;border-radius:12px;padding:20px;min-width:320px;max-width:90vw;box-shadow:0 10px 30px rgba(0,0,0,0.5);}.mt{font-size:16px;font-weight:700;margin-bottom:16px;color:#258df4;}.mr2{display:flex;align-items:center;gap:8px;margin-bottom:20px;flex-wrap:wrap;}.mi{flex:1;height:36px;padding:0 8px;background:#071a31;border:1px solid #2a6da8;color:#fff;border-radius:6px;font-size:14px;text-align:center;}.mi:focus{border-color:#258df4;outline:none;}.ma{width:32px;height:32px;background:#3a3a3a;border:1px solid #2a6da8;border-radius:6px;cursor:pointer;display:inline-flex;align-items:center;justify-content:center;color:#fff;font-weight:bold;}.ma:hover{background:#4a4a4a;color:#258df4;}.mb{display:flex;gap:8px;justify-content:flex-end;margin-top:16px;}.ta{width:100%;padding:10px;background:#071a31;border:1px solid #2a6da8;color:#fff;border-radius:8px;font-family:monospace;min-height:100px;}.te-row{margin-bottom:12px;display:flex;align-items:center;gap:8px;flex-wrap:wrap;}.te-lb{width:70px;color:#ccc;}.te-inp{flex:1;background:#071a31;border:1px solid #2a6da8;color:#fff;padding:6px;border-radius:6px;}.esl{cursor:pointer;padding:8px 12px;border:1px solid #2a6da8;border-radius:6px;margin-bottom:5px;display:flex;align-items:center;gap:8px;transition:all 0.25s;background:rgba(255,255,255,0.02);}.esl:hover{background:rgba(97,175,239,0.1);transform:translateX(4px);border-color:#258df4;}.esl.ac{background:rgba(97,175,239,0.2);border-color:#258df4;box-shadow:0 0 8px rgba(97,175,239,0.3);}.enm{flex:1;font-size:12px;font-weight:500;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}.stp{font-size:10px;color:#aaa;background:rgba(255,255,255,0.08);padding:2px 8px;border-radius:12px;margin-right:4px;flex-shrink:0;}.eq-panel{background:#071a31;border:1px solid #2a6da8;border-radius:10px;padding:12px;margin-top:8px;}.eq-sub{display:flex;margin-bottom:12px;background:#0d315a;border-radius:8px;overflow:hidden;border:1px solid #2a6da8;padding:3px;gap:6px;}.eq-sub button{flex:1;padding:6px;background:none;border:none;color:#aaa;font-size:12px;cursor:pointer;font-weight:600;transition:all 0.2s;border-radius:6px;}.eq-sub button.active{background:#258df4;color:#000;}.trait-row{display:flex;align-items:center;gap:12px;padding:6px 0;border-bottom:1px solid #2a6da8;}.trait-desc{flex:1;font-size:12px;color:#ccc;overflow:hidden;text-overflow:ellipsis;}.set-card{background:rgba(97,175,239,0.1);border:1px solid #258df4;border-radius:12px;padding:12px;margin-bottom:8px;cursor:pointer;transition:0.2s;}.set-card:hover{background:rgba(97,175,239,0.2);transform:translateX(4px);}.set-name{font-weight:700;color:#258df4;margin-bottom:4px;}.set-desc{font-size:11px;color:#aaa;margin-bottom:4px;}.set-eff{font-size:10px;color:#5eead4;font-family:monospace;}.dv{height:1px;background:linear-gradient(90deg,transparent,#2a6da8,transparent);margin:12px 0;}.vl{background:#071a31;border:1px solid #2a6da8;border-radius:20px;padding:4px 12px;font-family:monospace;}.dw{position:relative;min-width:140px;}.dw-t{background:#071a31;border:1px solid #2a6da8;border-radius:40px;padding:6px 12px;display:flex;justify-content:space-between;align-items:center;cursor:pointer;}.dw-o{position:absolute;top:100%;left:0;right:0;background:#071a31;border:1px solid #666;border-radius:12px;max-height:200px;overflow-y:auto;z-index:60;display:none;}.dw-o.open{display:block;}.dw-op{padding:6px 12px;cursor:pointer;}.dw-op:hover{background:#3a5f7f;}.b{background:#3a3a3a;border:1px solid #2a6da8;color:#fff;padding:5px 12px;border-radius:30px;cursor:pointer;font-size:12px;transition:0.2s;display:inline-flex;align-items:center;gap:4px;}.b:hover{background:#4a4a4a;}.b.pr{background:#258df4;border-color:transparent;color:#000;}.b.dn{background:#e06c75;border-color:transparent;}.b.tl{background:rgba(97,175,239,0.2);border-color:#258df4;color:#258df4;}.b.sm{padding:3px 10px;font-size:11px;}.sr{max-height:280px;overflow-y:auto;}.var-row{display:flex;align-items:center;gap:8px;padding:6px 8px;border-bottom:1px solid #21598d;border-radius:4px;margin-bottom:2px;}.var-row:hover{background:rgba(97,175,239,0.1);}.var-nm{flex:1;font-size:12px;color:#ccc;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-weight:500;}.var-val{font-family:monospace;font-size:12px;color:#5eead4;min-width:60px;text-align:center;cursor:pointer;padding:3px 8px;border-radius:6px;background:#071a31;border:1px solid #2a6da8;font-weight:600;}.var-val:hover{background:rgba(97,175,239,0.2);border-color:#258df4;color:#258df4;}.batch-bar{display:flex;gap:8px;align-items:center;padding:8px 10px;background:#071a31;border-radius:8px;border:1px solid #2a6da8;flex-wrap:wrap;margin-top:8px;}.batch-bar .lb{font-size:12px;color:#aaa;flex:0 0 auto;font-weight:600;}.sw-row{display:flex;align-items:center;justify-content:space-between;padding:8px 0;border-bottom:1px solid #21598d;cursor:pointer;border-radius:6px;margin-bottom:2px;min-height:40px;}.sw-row:hover{background:rgba(97,175,239,0.05);padding-left:8px;padding-right:8px;}.sw-info{flex:1;min-width:0;margin-right:12px;}.sw-name{font-size:13px;color:#e0e0e0;font-weight:500;margin-bottom:2px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}.add-sub-tabs{display:flex;gap:6px;margin-bottom:16px;flex-wrap:wrap;border-bottom:1px solid #21598d;padding-bottom:8px;}.add-sub-tab{background:#071a31;border:1px solid #2a6da8;border-radius:30px;padding:6px 14px;font-size:12px;cursor:pointer;transition:0.2s;color:#ccc;}.add-sub-tab.active{background:#258df4;color:#000;border-color:#258df4;}.add-panel{background:#0d315a;border-radius:12px;padding:8px;}.itm-list{max-height:320px;overflow-y:auto;}';document.head.appendChild(style);if(typeof Cheat_Menu==='undefined') Cheat_Menu={};function ss(v){return v!=null&&String(v).trim()||'';}function escH(s){return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');}function fmtTr(t){var c=t.code,d=t.dataId,v=t.value;var pn=window.__HUAMEI_PARAM_NAMES;if(c===21){var n=pn[d]||('参数'+d),p=Math.round((v-1)*100);return n+' '+(p>=0?'+':'')+p+'%';}if(c===22){var names=['物理命中率','物理回避率','物理暴击率','暴击回避率','魔法回避率','魔法反射','物理反击','HP自动恢复率','MP自动恢复率','TP自动恢复率'];var name22=names[d]||('参数'+d);return name22+' +'+(Math.round(v*100))+'%';}if(c===23){var spNames=['受到攻击概率','防御效果','技能治疗效果','物品效果提升','MP消耗率','TP补充率','受到物理伤害率','受到魔法伤害率','受到地形伤害率','经验获取率'];var name23=spNames[d]||('特殊能力'+d);return name23+' x'+v;}if(c===11){var n2=$dataSystem.elements[d]||('元素'+d),p2=Math.round((v-1)*100);return n2+'伤害'+(p2>=0?'+':'')+p2+'%';}if(c===13){var n4=($dataStates[d]&&$dataStates[d].name)||('状态'+d);var resist=Math.round((1-v)*100);return n4+'抗性 +'+resist+'%';}if(c===14){var n5=($dataStates[d]&&$dataStates[d].name)||('状态'+d);return '免疫 '+n5;}if(c===31){var elem=$dataSystem.elements[d]||('元素'+d);return '攻击附带 '+elem;}if(c===32){var st=$dataStates[d]?$dataStates[d].name:'状态'+d;return '攻击附加 '+st+' ('+Math.round(v*100)+'%)';}if(c===34){return '攻击次数 +'+v;}if(c===62){var aiNames=['自动战斗','防御','掩护','保留TP'];return aiNames[d]||('战斗AI'+d);}if(c===64){var sysNames={1:'完全不遇敌',2:'取消偷袭',3:'概率先手',4:'双倍金币',5:'双倍掉落'};return sysNames[d]||('系统能力'+d);}var rn=null;try{if($dataSkills[d]&&$dataSkills[d].name)rn=$dataSkills[d].name;else if($dataItems[d]&&$dataItems[d].name)rn=$dataItems[d].name;else if($dataWeapons[d]&&$dataWeapons[d].name)rn=$dataWeapons[d].name;else if($dataArmors[d]&&$dataArmors[d].name)rn=$dataArmors[d].name;}catch(ex){}if(rn)return'特性['+c+'] '+rn+(v!==1?' x'+v:'');return'特性['+c+','+d+']'+(v!==1?' x'+v:'');}function slTN(t){var map={1:'武器',2:'盾牌',3:'头部',4:'身体',5:'饰品'};return map[t]||('槽位'+t);}function dwH(id,arr,sv){var sl='';for(var i=0;i<arr.length;i++){if(String(arr[i].v)===String(sv))sl=arr[i].l;}var oi='';for(var i=0;i<arr.length;i++){oi+='<div class="dw-op'+(String(arr[i].v)===String(sv)?' sel':'')+'" data-v="'+arr[i].v+'">'+arr[i].l+'</div>';}return'<div class="dw" id="'+id+'" data-value="'+sv+'"><div class="dw-t"><span class="dw-lb">'+sl+'</span><span class="dw-ar">▼</span></div><div class="dw-o">'+oi+'</div></div>';}function gdv(id){var e=document.getElementById(id);return e?e.dataset.value:null;}function initDW(ct){var dws=ct.querySelectorAll('.dw');for(var i=0;i<dws.length;i++){(function(s){var tr=s.querySelector('.dw-t'),op=s.querySelector('.dw-o');tr.onclick=function(e){e.stopPropagation();if(op.classList.contains('open'))closeDW(s);else{closeAllDW();op.classList.add('open');tr.classList.add('open');}};var ops=op.querySelectorAll('.dw-op');for(var j=0;j<ops.length;j++){(function(o){o.onclick=function(e){e.stopPropagation();s.dataset.value=o.dataset.v;var allops=op.querySelectorAll('.dw-op');for(var k=0;k<allops.length;k++)allops[k].classList.remove('sel');o.classList.add('sel');s.querySelector('.dw-lb').textContent=o.textContent;closeDW(s);};})(ops[j]);}})(dws[i]);}}function closeDW(s){if(!s)return;var o=s.querySelector('.dw-o'),t=s.querySelector('.dw-t');if(o)o.classList.remove('open');if(t)t.classList.remove('open');}function closeAllDW(){var ops=document.querySelectorAll('.dw-o.open');for(var i=0;i<ops.length;i++)closeDW(ops[i].closest('.dw'));}function pN(title,def,cb){var w=document.createElement('div');w.className='mw';var m=document.createElement('div');m.className='md';m.innerHTML='<div class="mt">'+title+'</div><div class="mr2"><button class="ma" data-d="-1000">-1k</button><button class="ma" data-d="-100">-100</button><button class="ma" data-d="-10">-10</button><button class="ma" data-d="-1">-1</button><input class="mi" type="text" inputmode="decimal" value="'+def+'" autofocus><button class="ma" data-d="1">+1</button><button class="ma" data-d="10">+10</button><button class="ma" data-d="100">+100</button><button class="ma" data-d="1000">+1k</button><button class="ma" data-clear="1">✖</button></div><div class="mb"><button class="b" id="cmC">取消</button><button class="b pr" id="cmO">确认</button></div>';w.appendChild(m);document.querySelector('#cheatMainMenu').appendChild(w);var inp=m.querySelector('.mi');inp.addEventListener('keydown',function(e){if(e.key==='Enter')ok();if(e.key==='Escape')cancel();});var btns=m.querySelectorAll('.ma');for(var i=0;i<btns.length;i++){if(btns[i].dataset.clear){btns[i].onclick=function(){inp.value='';};}else{btns[i].onclick=function(){var v=parseFloat(inp.value)||0;v+=Number(this.dataset.d);inp.value=v;};}}function ok(){var v=inp.value.trim();if(v!==''&&!isNaN(Number(v)))cb(Number(v));else toast('请输入有效数值','error');w.remove();}function cancel(){w.remove();}m.querySelector('#cmO').onclick=ok;m.querySelector('#cmC').onclick=cancel;w.onclick=function(e){if(e.target===w)cancel();};}function pT(title,def,cb){var w=document.createElement('div');w.className='mw';var m=document.createElement('div');m.className='md';m.innerHTML='<div class="mt">'+title+'</div><textarea class="ta">'+escH(def||'')+'</textarea><div class="mb" style="justify-content:space-between"><button class="b" id="textClearBtn">✖ 清空</button><div><button class="b" id="cmC">取消</button><button class="b pr" id="cmO">确认</button></div></div>';w.appendChild(m);document.querySelector('#cheatMainMenu').appendChild(w);var ta=m.querySelector('.ta');m.querySelector('#textClearBtn').onclick=function(){ta.value='';ta.focus();};function ok(){cb(ta.value);w.remove();}function cancel(){w.remove();}m.querySelector('#cmO').onclick=ok;m.querySelector('#cmC').onclick=cancel;w.onclick=function(e){if(e.target===w)cancel();};}function pTE(title,trait,cb){var w=document.createElement('div');w.className='mw';var m=document.createElement('div');m.className='md';var pvId='tePv'+Date.now();m.innerHTML='<div class="mt">'+title+'</div><div class="te-row"><span class="te-lb">特性代码</span><div style="display:flex;gap:4px;align-items:center;"><input class="te-inp" id="teC" type="text" inputmode="numeric" value="'+trait.code+'"><button class="b sm" data-clear="teC">✖</button></div></div><div class="te-row"><span class="te-lb">目标ID</span><div style="display:flex;gap:4px;align-items:center;"><input class="te-inp" id="teD" type="text" inputmode="numeric" value="'+trait.dataId+'"><button class="b sm" data-clear="teD">✖</button></div></div><div class="te-row"><span class="te-lb">数值</span><div style="display:flex;gap:4px;align-items:center;"><input class="te-inp" id="teV" type="text" inputmode="decimal" value="'+trait.value+'"><button class="b sm" data-clear="teV">✖</button></div></div><div style="font-size:10px;color:#aaa;margin-bottom:8px;padding:4px 8px;background:#071a31;border-radius:6px" id="'+pvId+'">当前: '+fmtTr(trait)+'</div><div class="mb"><button class="b" id="teN">取消</button><button class="b pr" id="teO">确认</button></div>';w.appendChild(m);document.querySelector('#cheatMainMenu').appendChild(w);function upd(){var c2=parseInt(m.querySelector('#teC').value)||0,d2=parseInt(m.querySelector('#teD').value)||0,v2=parseFloat(m.querySelector('#teV').value)||0;document.getElementById(pvId).textContent='当前: '+fmtTr({code:c2,dataId:d2,value:v2});}m.querySelector('#teC').addEventListener('input',upd);m.querySelector('#teD').addEventListener('input',upd);m.querySelector('#teV').addEventListener('input',upd);m.querySelectorAll('[data-clear]').forEach(function(btn){btn.onclick=function(){var tid=btn.getAttribute('data-clear');var inp=m.querySelector('#'+tid);if(inp){inp.value='';upd();}};});function ok(){var c2=parseInt(m.querySelector('#teC').value),d2=parseInt(m.querySelector('#teD').value),v2=parseFloat(m.querySelector('#teV').value);if(isNaN(c2)||isNaN(d2)||isNaN(v2)){toast('请输入有效数值','error');return;}cb({code:c2,dataId:d2,value:v2});w.remove();}function cancel(){w.remove();}m.querySelector('#teO').onclick=ok;m.querySelector('#teN').onclick=cancel;w.onclick=function(e){if(e.target===w)cancel();};}function confirm2(msg,cb){var w=document.createElement('div');w.className='mw';var m=document.createElement('div');m.className='md';m.innerHTML='<div class="mt">'+msg+'</div><div class="mb"><button class="b" id="cfN">取消</button><button class="b pr" id="cfY">确认</button></div>';w.appendChild(m);document.querySelector('#cheatMainMenu').appendChild(w);w.onclick=function(e){if(e.target===w)w.remove();};m.querySelector('#cfN').onclick=function(){w.remove();};m.querySelector('#cfY').onclick=function(){w.remove();cb();};}var tc=document.createElement('div');tc.id='tC';tc.style.position='fixed';tc.style.bottom='24px';tc.style.right='24px';tc.style.zIndex='2147483650';tc.style.display='flex';tc.style.flexDirection='column-reverse';tc.style.gap='10px';tc.style.pointerEvents='none';document.body.appendChild(tc);function toast(m,t,d){t=t||'info';d=d||2800;var e=document.createElement('div');e.className='ts '+t;var icons={info:'ℹ️',success:'✅',warning:'⚠️',error:'❌'};e.innerHTML='<span class="ts-i">'+(icons[t]||'ℹ️')+'</span><span>'+m+'</span>';e.style.padding='10px 16px';e.style.borderRadius='10px';e.style.fontSize='12px';e.style.fontWeight='600';e.style.color='#f0f0f0';e.style.pointerEvents='auto';e.style.animation='ti 0.35s';e.style.minWidth='180px';e.style.boxShadow='0 8px 32px rgba(0,0,0,0.4)';e.style.display='flex';e.style.alignItems='center';e.style.gap='10px';e.style.border='1px solid rgba(255,255,255,0.08)';e.style.backdropFilter='blur(16px)';if(t==='info')e.style.background='rgba(22,27,34,0.95)';else if(t==='success')e.style.background='rgba(19,42,26,0.95)';else if(t==='warning')e.style.background='rgba(42,32,16,0.95)';else e.style.background='rgba(42,16,19,0.95)';tc.appendChild(e);setTimeout(function(){e.style.animation='to 0.3s forwards';setTimeout(function(){e.remove();},300);},d);}var TRAIT_TYPES=[{v:21,l:'基础参数倍率'},{v:22,l:'追加能力'},{v:23,l:'特殊能力'},{v:11,l:'元素伤害倍率'},{v:13,l:'状态抗性率'},{v:14,l:'状态免疫'},{v:32,l:'攻击附加状态'},{v:31,l:'攻击附带属性'},{v:34,l:'攻击次数增加'},{v:62,l:'战斗AI'},{v:64,l:'系统能力'}];var TRAIT_DEFAULTS={21:1.2,22:1,23:2,11:1.2,13:0.3,14:1,32:0.3,31:1,34:1,62:1,64:1};function getTraitTargets(code){var pn=window.__HUAMEI_PARAM_NAMES;if(code===21)return pn.map(function(p,i){return{v:i,l:p||('参数'+i)};});if(code===22){var names=['物理命中率','物理回避率','物理暴击率','暴击回避率','魔法回避率','魔法反射','物理反击','HP自动恢复率','MP自动恢复率','TP自动恢复率'];var result=[];for(var i=0;i<pn.length;i++){var label=(i<names.length)?names[i]:(pn[i]||('参数'+i));result.push({v:i,l:label});}return result;}if(code===11){var r=[];if($dataSystem.elements)$dataSystem.elements.forEach(function(e,i){if(i>0&&ss(e))r.push({v:i,l:e});});return r.length?r:[{v:0,l:'无元素'}];}if(code===13||code===14||code===32){var r2=[];for(var j=1;j<$dataStates.length;j++)if($dataStates[j]){var n=ss($dataStates[j].name);if(n)r2.push({v:j,l:n});}return r2;}if(code===31){var r3=[];if($dataSystem.elements)$dataSystem.elements.forEach(function(e,i){if(i>0&&ss(e))r3.push({v:i,l:e});});return r3.length?r3:[{v:0,l:'无属性'}];}if(code===34)return[{v:0,l:'默认'}];if(code===62)return[{v:0,l:'自动战斗'},{v:1,l:'防御'},{v:2,l:'掩护'},{v:3,l:'保留TP'}];if(code===64)return[{v:1,l:'完全不遇敌'},{v:2,l:'取消偷袭'},{v:3,l:'概率先手'},{v:4,l:'双倍金币'},{v:5,l:'双倍掉落'}];if(code===23){var spNames=['受到攻击概率','防御效果','技能治疗效果','物品效果提升','MP消耗率','TP补充率','受到物理伤害率','受到魔法伤害率','受到地形伤害率','经验获取率'];return spNames.map(function(n,i){return{v:i,l:n};});}return[];}function showAddTraitDialog(item,onDone){var w=document.createElement('div');w.className='mw';var m=document.createElement('div');m.className='md';m.innerHTML='<div class="mt">选择特性类型</div><div class="sr" style="max-height:300px">'+TRAIT_TYPES.map(function(tt){return '<div class="dw-op" data-tc="'+tt.v+'" style="padding:10px 12px;font-size:12px">'+tt.l+'</div>';}).join('')+'</div><div class="mb"><button class="b" id="tcC">取消</button></div>';w.appendChild(m);document.querySelector('#cheatMainMenu').appendChild(w);w.onclick=function(ev){if(ev.target===w)w.remove();};m.querySelector('#tcC').onclick=function(){w.remove();};m.querySelectorAll('[data-tc]').forEach(function(op){op.onclick=function(ev){ev.stopPropagation();var code=parseInt(op.dataset.tc);var tgts=getTraitTargets(code);w.remove();if(!tgts.length){toast('该类型无可用目标','warning');return;}var w2=document.createElement('div');w2.className='mw';var m2=document.createElement('div');m2.className='md';m2.innerHTML='<div class="mt">选择目标</div><div class="sr" style="max-height:300px">'+tgts.map(function(tg){return '<div class="dw-op" data-td="'+tg.v+'" style="padding:10px 12px;font-size:12px">'+tg.l+'</div>';}).join('')+'</div><div class="mb"><button class="b" id="tdC">取消</button></div>';w2.appendChild(m2);document.querySelector('#cheatMainMenu').appendChild(w2);w2.onclick=function(ev2){if(ev2.target===w2)w2.remove();};m2.querySelector('#tdC').onclick=function(){w2.remove();};m2.querySelectorAll('[data-td]').forEach(function(op2){op2.onclick=function(ev3){ev3.stopPropagation();var dataId=parseInt(op2.dataset.td);w2.remove();pTE('编辑特性值',{code:code,dataId:dataId,value:TRAIT_DEFAULTS[code]||1},function(nt){if(!item.traits)item.traits=[];item.traits.push(nt);if(onDone)onDone();toast('特性已添加','success');});};});};});}Cheat_Menu._eqSlot=0;Cheat_Menu._eqSub='base';Cheat_Menu.god_mode=function(actor){if(!actor||actor.god_mode)return;actor.god_mode=true;actor.gainHp_bk=actor.gainHp;actor.gainHp=function(val){this.gainHp_bk(this.mhp);};actor.setHp_bk=actor.setHp;actor.setHp=function(val){this.setHp_bk(this.mhp);};actor.gainMp_bk=actor.gainMp;actor.gainMp=function(val){this.gainMp_bk(this.mmp);};actor.setMp_bk=actor.setMp;actor.setMp=function(val){this.setMp_bk(this.mmp);};actor.gainTp_bk=actor.gainTp;actor.gainTp=function(val){this.gainTp_bk(this.maxTp());};actor.setTp_bk=actor.setTp;actor.setTp=function(val){this.setTp_bk(this.maxTp());};actor.paySkillCost_bk=actor.paySkillCost;actor.paySkillCost=function(){};actor.god_interval=setInterval(function(){actor.gainHp(actor.mhp);actor.gainMp(actor.mmp);actor.gainTp(actor.maxTp());},100);};Cheat_Menu.god_mode_off=function(actor){if(!actor||!actor.god_mode)return;actor.god_mode=false;actor.gainHp=actor.gainHp_bk;actor.setHp=actor.setHp_bk;actor.gainMp=actor.gainMp_bk;actor.setMp=actor.setMp_bk;actor.gainTp=actor.gainTp_bk;actor.setTp=actor.setTp_bk;actor.paySkillCost=actor.paySkillCost_bk;clearInterval(actor.god_interval);};Cheat_Menu.setPartyHp=function(hp,aliveOnly){var members=$gameParty.allMembers();for(var i=0;i<members.length;i++){var m=members[i];if(!aliveOnly||m._hp>0)m.setHp(hp);}};Cheat_Menu.setPartyMp=function(mp,aliveOnly){var members=$gameParty.allMembers();for(var i=0;i<members.length;i++){var m=members[i];if(!aliveOnly||m._hp>0)m.setMp(mp);}};Cheat_Menu.setPartyTp=function(tp,aliveOnly){var members=$gameParty.allMembers();for(var i=0;i<members.length;i++){var m=members[i];if(!aliveOnly||m._hp>0)m.setTp(tp);}};Cheat_Menu.recoverPartyFull=function(aliveOnly){var members=$gameParty.allMembers();for(var i=0;i<members.length;i++){var m=members[i];if(!aliveOnly||m._hp>0){m.setHp(m.mhp);m.setMp(m.mmp);m.setTp(m.maxTp());}}};Cheat_Menu.setEnemyHp=function(hp,aliveOnly){var members=$gameTroop.members();for(var i=0;i<members.length;i++){var e=members[i];if(e&&(!aliveOnly||e._hp>0))e.setHp(hp);}};Cheat_Menu.giveExp=function(actor,amt){if(actor)actor.gainExp(amt);};Cheat_Menu.giveGold=function(amt){$gameParty.gainGold(amt);};Cheat_Menu.clearActorStates=function(actor){if(actor&&actor._states)actor.clearStates();};Cheat_Menu.clearPartyStates=function(){var members=$gameParty.allMembers();for(var i=0;i<members.length;i++)Cheat_Menu.clearActorStates(members[i]);};Cheat_Menu._centerAfterTransfer=false;Cheat_Menu.teleport=function(mapId,x,y){if(!$dataMapInfos||!$dataMapInfos[mapId]){toast('地图 '+mapId+' 不存在！','error');return;}Cheat_Menu._centerAfterTransfer=true;$gamePlayer.reserveTransfer(mapId,x||0,y||0,$gamePlayer.direction(),0);};Cheat_Menu.moveSpeedMultiplier=1.0;Cheat_Menu.savedPositions=[];for(var si=0;si<10;si++)Cheat_Menu.savedPositions.push({mapId:-1,x:-1,y:-1});Cheat_Menu.savePosition=function(slot){Cheat_Menu.savedPositions[slot]={mapId:$gameMap.mapId(),x:$gamePlayer.x,y:$gamePlayer.y};};Cheat_Menu.recallPosition=function(slot){var p=Cheat_Menu.savedPositions[slot];if(p.mapId!==-1)Cheat_Menu.teleport(p.mapId,p.x,p.y);};Cheat_Menu.noClip=false;Cheat_Menu.noEncounter=false;Cheat_Menu.infiniteGold=false;Cheat_Menu.infiniteItems=false;Cheat_Menu.invincible=false;Cheat_Menu.infiniteMp=false;Cheat_Menu.infiniteTp=false;Cheat_Menu.physKill=false;Cheat_Menu.magicKill=false;Cheat_Menu.dropRateBoost=false;Cheat_Menu.dropRateMultiplier=1;Cheat_Menu.autoBattle=false;Cheat_Menu.currentTab='player';Cheat_Menu.battleSpeed=1.0;Cheat_Menu.expRate=1.0;Cheat_Menu.weaponExpRate=1.0;Cheat_Menu.antiCheatEnabled=false;Cheat_Menu.unlimitedPartyMembers=false;Cheat_Menu.unlimitedBattleMembers=false;Cheat_Menu.hideFloatBtn=false;Cheat_Menu.instantWin=function(){if(!(SceneManager._scene instanceof Scene_Battle)){alert('仅能在战斗中执行一键胜利！');return;}$gameTroop.members().forEach(e=>{if(e&&e._hp>0){e.setHp(0);e.performCollapse();}});BattleManager.processVictory();};Cheat_Menu.sellAllSellableItems=function(){if(typeof $gameParty==='undefined'){toast('无法获取游戏数据','error');return;}var totalGold=0;var equippedIds={w:{},a:{}};$gameParty.allMembers().forEach(function(actor){actor.equips().forEach(function(eq){if(eq&&eq.wtypeId)equippedIds.w[eq.id]=true;else if(eq&&eq.atypeId)equippedIds.a[eq.id]=true;});});var itemsToSell=[];$dataItems.forEach(function(item,id){if(!item||id===0)return;var count=$gameParty.numItems(item);if(count>0&&item.price>0){var sellPrice=Math.floor(item.price/2);var gain=sellPrice*count;totalGold+=gain;itemsToSell.push({item:item,count:count});}});$dataWeapons.forEach(function(weapon,id){if(!weapon||id===0)return;if(equippedIds.w[id])return;var count=$gameParty.numItems(weapon);if(count>0&&weapon.price>0){var sellPrice=Math.floor(weapon.price/2);var gain=sellPrice*count;totalGold+=gain;itemsToSell.push({item:weapon,count:count});}});$dataArmors.forEach(function(armor,id){if(!armor||id===0)return;if(equippedIds.a[id])return;var count=$gameParty.numItems(armor);if(count>0&&armor.price>0){var sellPrice=Math.floor(armor.price/2);var gain=sellPrice*count;totalGold+=gain;itemsToSell.push({item:armor,count:count});}});if(itemsToSell.length===0){toast('没有可出售的物品或装备','info');return;}confirm2('出售 '+itemsToSell.length+' 种物品/装备，共获得 '+totalGold+' G，确认执行？',function(){itemsToSell.forEach(function(s){$gameParty.loseItem(s.item,s.count);});$gameParty.gainGold(totalGold);toast('出售完成，获得 '+totalGold+' G','success');});};function installAntiCheat(){if(Cheat_Menu.antiCheatEnabled)return;Cheat_Menu.antiCheatEnabled=true;const noop=()=>{};const consoleMethods=['log','info','warn','error','debug','trace'];for(let m of consoleMethods){if(window.console[m]&&!window.console[m]._cheatPatched){window.console['_orig_'+m]=window.console[m];window.console[m]=function(...args){if(Cheat_Menu.antiCheatEnabled)return;window.console['_orig_'+m].apply(console,args);};window.console[m]._cheatPatched=true;}}Object.defineProperty(window,'__DEVTOOLS__',{get:()=>false,set:noop});Object.defineProperty(window,'__REACT_DEVTOOLS_GLOBAL_HOOK__',{get:()=>undefined});const origEval=window.eval;window.eval=function(str){if(Cheat_Menu.antiCheatEnabled&&typeof str==='string'&&(str.includes('devtools')||str.includes('debugger')||str.includes('_isDev')) )return undefined;return origEval.call(window,str);};const origAddEventListener=EventTarget.prototype.addEventListener;EventTarget.prototype.addEventListener=function(type,listener,options){if(Cheat_Menu.antiCheatEnabled&&type==='devtoolschange')return;return origAddEventListener.call(this,type,listener,options);};const origSetInterval=window.setInterval;window.setInterval=function(fn,delay,...args){if(Cheat_Menu.antiCheatEnabled&&delay<50&&typeof fn==='function'&&fn.toString().includes('check'))return -1;return origSetInterval.call(window,fn,delay,...args);};const origGetItem=Storage.prototype.getItem;Storage.prototype.getItem=function(key){if(Cheat_Menu.antiCheatEnabled&&key==='RPG_AntiCheat')return null;return origGetItem.call(this,key);};const origSetItem=Storage.prototype.setItem;Storage.prototype.setItem=function(key,val){if(Cheat_Menu.antiCheatEnabled&&key==='RPG_AntiCheat')return;origSetItem.call(this,key,val);};if(window.nw){const win=nw.Window.get();win.eval=function(str){if(Cheat_Menu.antiCheatEnabled&&typeof str==='string'&&str.includes('devtools'))return;return win._origEval?win._origEval(str):eval(str);};win.showDevTools=function(){if(!Cheat_Menu.antiCheatEnabled)win._origShowDevTools?win._origShowDevTools():win.showDevTools();};win._origShowDevTools=win.showDevTools;win.showDevTools=function(){if(Cheat_Menu.antiCheatEnabled)return;win._origShowDevTools();};}}function installHooks(){const origIsMapPassable=Game_Player.prototype.isMapPassable;Game_Player.prototype.isMapPassable=function(x,y,d){return Cheat_Menu.noClip||origIsMapPassable.call(this,x,y,d);};const origEncounter=Game_Player.prototype.executeEncounter;Game_Player.prototype.executeEncounter=function(){return Cheat_Menu.noEncounter?false:origEncounter.call(this);};const origLoseGold=Game_Party.prototype.loseGold;Game_Party.prototype.loseGold=function(amt){if(Cheat_Menu.infiniteGold)this.gainGold(amt);else origLoseGold.call(this,amt);};const origLoseItem=Game_Party.prototype.loseItem;Game_Party.prototype.loseItem=function(item,amt,equip){if(Cheat_Menu.infiniteItems&&amt>0)this.gainItem(item,amt);else origLoseItem.call(this,item,amt,equip);};const origSetHp=Game_Battler.prototype.setHp;Game_Battler.prototype.setHp=function(hp){if(this.isActor()&&Cheat_Menu.invincible)hp=this.mhp;origSetHp.call(this,hp);};setInterval(()=>{if(typeof $gameParty!=='undefined' && $gameParty && (Cheat_Menu.infiniteMp||Cheat_Menu.infiniteTp)){try{var members=$gameParty.allMembers();for(var i=0;i<members.length;i++){var a=members[i];if(Cheat_Menu.infiniteMp)a._mp=a.mmp;if(Cheat_Menu.infiniteTp)a._tp=100;}}catch(e){}}},100);const origMakeDamage=Game_Action.prototype.makeDamageValue;Game_Action.prototype.makeDamageValue=function(target,crit){let val=origMakeDamage.call(this,target,crit);if(target.isEnemy()){if(this.isPhysical()&&Cheat_Menu.physKill)val*=1000;if(this.isMagical()&&Cheat_Menu.magicKill)val*=1000;}return val;};const origMakeDropItems=Game_Enemy.prototype.makeDropItems;Game_Enemy.prototype.makeDropItems=function(){let dropItems=[];if(Cheat_Menu.dropRateBoost){const enemy=this.enemy();if(enemy&&enemy.dropItems){for(let i=0;i<enemy.dropItems.length;i++){const di=enemy.dropItems[i];if(di&&di.kind>0){const item=this.itemObject(di.kind,di.dataId);if(item)dropItems.push(item);}}}}else{dropItems=origMakeDropItems.call(this);}const mult=Math.max(0,Cheat_Menu.dropRateMultiplier||1);if(mult!==1&&dropItems.length){let multiplied=[];for(let i=0;i<dropItems.length;i++){for(let m=0;m<mult;m++)multiplied.push(dropItems[i]);}dropItems=multiplied;}return dropItems;};if(!Cheat_Menu._battleSpeedPatched&&typeof Scene_Battle!=='undefined'){Cheat_Menu._battleSpeedPatched=true;const origUpdate=Scene_Battle.prototype.update;Scene_Battle.prototype.update=function(){let spd=Math.max(0.1,Cheat_Menu.battleSpeed||1.0);if(spd===1.0){origUpdate.call(this);return;}if(this._cheatAcc===undefined)this._cheatAcc=0;this._cheatAcc+=spd;while(this._cheatAcc>=1.0){origUpdate.call(this);this._cheatAcc-=1.0;}};}if(!Cheat_Menu._autoBattlePatched){Cheat_Menu._autoBattlePatched=true;const _sceneBattleUpdate=Scene_Battle.prototype.update;Scene_Battle.prototype.update=function(){_sceneBattleUpdate.call(this);if(Cheat_Menu.autoBattle){const aw=SceneManager._scene._actorCommandWindow;if(aw&&aw.visible&&aw.active&&!aw._autoConfirmed){aw._autoConfirmed=true;aw.select(0);aw.processOk();}const ew=SceneManager._scene._enemyWindow;if(ew&&ew.visible&&ew.active&&!ew._autoConfirmed){ew._autoConfirmed=true;ew.select(0);ew.processOk();}if((!aw||!aw.active)&&(!ew||!ew.active)){if(SceneManager._scene._actorCommandWindow)SceneManager._scene._actorCommandWindow._autoConfirmed=false;if(SceneManager._scene._enemyWindow)SceneManager._scene._enemyWindow._autoConfirmed=false;}}};}const origGainExp=Game_Party.prototype.gainExp;Game_Party.prototype.gainExp=function(exp,show){let finalExp=exp;if(Cheat_Menu.expRate!==1)finalExp=Math.floor(exp*Cheat_Menu.expRate);origGainExp.call(this,finalExp,show);};const origRealMoveSpeed=Game_Player.prototype.realMoveSpeed;Game_Player.prototype.realMoveSpeed=function(){let base=origRealMoveSpeed.call(this);let mult=Cheat_Menu.moveSpeedMultiplier;let eff=1+(mult-1)*0.5;if(eff<0.1)eff=0.1;return base*eff;};const origMaxMembers=Game_Party.prototype.maxMembers;Game_Party.prototype.maxMembers=function(){if(Cheat_Menu.unlimitedPartyMembers)return 999;return origMaxMembers.call(this);};const origMaxBattleMembers=Game_Party.prototype.maxBattleMembers;Game_Party.prototype.maxBattleMembers=function(){if(Cheat_Menu.unlimitedBattleMembers)return 8;return origMaxBattleMembers.call(this);};if(Cheat_Menu.unlimitedBattleMembers&&typeof Window_BattleStatus!=='undefined'){const origRefresh=Window_BattleStatus.prototype.refresh;Window_BattleStatus.prototype.refresh=function(){origRefresh.call(this);const members=$gameParty.battleMembers();const count=members.length;if(count<=4)return;const itemHeight=this.itemHeight();const maxHeight=Graphics.boxHeight-this.y;let newHeight=count*itemHeight;if(newHeight>maxHeight){newHeight=maxHeight;this.overflow=true;}else this.overflow=false;this.height=newHeight;this.updatePadding();};const origUpdatePlacement=Window_BattleStatus.prototype.updatePlacement;Window_BattleStatus.prototype.updatePlacement=function(){origUpdatePlacement.call(this);if(Cheat_Menu.unlimitedBattleMembers){const members=$gameParty.battleMembers();const count=members.length;if(count<=4)return;const itemHeight=this.itemHeight();const totalHeight=count*itemHeight;const maxHeight=Graphics.boxHeight-this.y;if(totalHeight>maxHeight){this.height=maxHeight;this.overflow=true;}else{this.height=totalHeight;this.overflow=false;}this.updatePadding();}};const origItemRect=Window_BattleStatus.prototype.itemRect;Window_BattleStatus.prototype.itemRect=function(index){const rect=origItemRect.call(this,index);if(this.overflow&&rect){rect.y=index*this.itemHeight();}return rect;};}const origPerformTransfer=Game_Player.prototype.performTransfer;Game_Player.prototype.performTransfer=function(){origPerformTransfer.call(this);if(Cheat_Menu._centerAfterTransfer&&this._transferring===false&&$dataMap){Cheat_Menu._centerAfterTransfer=false;var w=$dataMap.width,h=$dataMap.height;var cx=Math.floor(w/2),cy=Math.floor(h/2);var maxAttempts=50;for(var a=0;a<maxAttempts;a++){var ox=cx+Math.floor(Math.random()*7)-3,oy=cy+Math.floor(Math.random()*7)-3;ox=Math.max(0,Math.min(w-1,ox));oy=Math.max(0,Math.min(h-1,oy));if($gameMap.isPassable(ox,oy,0)){cx=ox;cy=oy;break;}}this.setPosition(cx,cy);this.center(cx,cy);toast('已传送到地图中心','success');}};}function applyWeaponExpRate(rate){if(!$dataWeapons)return;if(rate<1)rate=1;for(var i=1;i<$dataWeapons.length;i++){var w=$dataWeapons[i];if(w&&w.traits){w.traits=w.traits.filter(function(t){return!(t.code===23&&t.dataId===9);});}}if(rate!==1){var weaponIds=[];var members=$gameParty.allMembers();for(var i=0;i<members.length;i++){var actor=members[i];var equips=actor.equips();for(var j=0;j<equips.length;j++){var eq=equips[j];if(eq&&eq.wtypeId){if(weaponIds.indexOf(eq.id)===-1)weaponIds.push(eq.id);}}}for(var i=0;i<weaponIds.length;i++){var wid=weaponIds[i];var w=$dataWeapons[wid];if(w&&w.traits){w.traits.push({code:23,dataId:9,value:rate});}}}}function renderEquipment(container){var actors=$gameParty.allMembers().filter(function(a){return a&&ss(a.name());}).map(function(a){return{v:a.actorId(),l:ss(a.name())};});var d0=actors.length?actors[0].v:1;var curSub=Cheat_Menu._eqSub||'base';container.innerHTML='<div class="cheat-section"><div class="cheat-section-title">装备信息</div><div class="cheat-row">'+dwH('eqActor',actors,d0)+'</div><div id="eqPanel"></div></div>';initDW(container);function refresh(){var panel=document.getElementById('eqPanel');if(!panel)return;var aid=parseInt(gdv('eqActor'));var actor=$gameActors.actor(aid);if(!actor){panel.innerHTML='<div class="cheat-row">请选择角色</div>';return;}var equips=actor.equips(),slots=actor.equipSlots();var slotIdx=Math.min(Cheat_Menu._eqSlot||0,equips.length-1);Cheat_Menu._eqSlot=slotIdx;var selEquip=equips[slotIdx];var slotsHtml='<div style="display:flex;flex-direction:column;gap:6px;margin-bottom:12px;">';for(var i=0;i<equips.length;i++){var eq=equips[i],tag='';if(eq){if(eq.wtypeId&&$dataSystem.weaponTypes) tag=' '+$dataSystem.weaponTypes[eq.wtypeId];else if(eq.atypeId&&$dataSystem.armorTypes) tag=' '+$dataSystem.armorTypes[eq.atypeId];}slotsHtml+='<div class="esl '+(slotIdx===i?'ac':'')+'" data-slot="'+i+'"><span class="stp">'+slTN(slots[i])+'</span><span class="enm">'+(eq?escH(eq.name)+tag:'(空)')+'</span>'+(eq?'<span style="font-size:10px;">ID:'+eq.id+'</span>':'')+'</div>';}slotsHtml+='</div>';if(!selEquip){panel.innerHTML=slotsHtml+'<div class="emp" style="margin-top:8px">该槽位未装备</div>';var esls=document.querySelectorAll('.esl');for(var i=0;i<esls.length;i++){(function(el){el.onclick=function(e){Cheat_Menu._eqSlot=parseInt(el.dataset.slot);refresh();};})(esls[i]);}return;}slotsHtml+='<div class="eq-sub"><button class="'+(curSub==='base'?'active':'')+'" data-sub="base">基础属性</button><button class="'+(curSub==='trait'?'active':'')+'" data-sub="trait">特性</button><button class="'+(curSub==='set'?'active':'')+'" data-sub="set">套装模板</button></div><div id="eqSubContent"></div>';panel.innerHTML=slotsHtml;var esls2=document.querySelectorAll('.esl');for(var i=0;i<esls2.length;i++){(function(el){el.onclick=function(e){Cheat_Menu._eqSlot=parseInt(el.dataset.slot);refresh();};})(esls2[i]);}var subBtns=document.querySelectorAll('.eq-sub button');for(var i=0;i<subBtns.length;i++){(function(btn){btn.onclick=function(e){curSub=btn.dataset.sub;Cheat_Menu._eqSub=curSub;refresh();};})(subBtns[i]);}var subC=document.getElementById('eqSubContent');if(!subC)return;var pn=window.__HUAMEI_PARAM_NAMES;if(curSub==='base'){var h='<div class="eq-panel"><div class="cheat-row"><span class="cheat-label">'+escH(selEquip.name)+'</span><button class="b tl sm" id="eqRename">改名</button></div>';if(selEquip.wtypeId)h+='<div class="cheat-row"><span class="cheat-label">武器类型</span><span class="vl">'+$dataSystem.weaponTypes[selEquip.wtypeId]+'</span></div>';if(selEquip.atypeId)h+='<div class="cheat-row"><span class="cheat-label">防具类型</span><span class="vl">'+$dataSystem.armorTypes[selEquip.atypeId]+'</span></div>';h+='<div class="cheat-row"><span class="cheat-label">价格</span><span class="vl">'+(selEquip.price||0)+'G</span><button class="b tl sm" id="eqPrice">改</button></div><div class="dv"></div><div class="cheat-row"><span class="cheat-label">基础属性</span><button class="b pr sm" id="eqFull">一键输入</button></div>';var hpVal=selEquip.params[0]||0;h+='<div class="cheat-row"><span class="cheat-label">'+pn[0]+'</span><span class="vl">'+hpVal+'</span><button class="b tl sm" data-param="0">改</button></div>';var mpVal=selEquip.params[1]||0;h+='<div class="cheat-row"><span class="cheat-label">'+pn[1]+'</span><span class="vl">'+mpVal+'</span><button class="b tl sm" data-param="1">改</button></div>';for(var i=2;i<pn.length;i++){var v=selEquip.params[i]||0;h+='<div class="cheat-row"><span class="cheat-label">'+pn[i]+'</span><span class="vl">'+v+'</span><button class="b tl sm" data-param="'+i+'">改</button></div>';}h+='</div>';subC.innerHTML=h;document.getElementById('eqRename').onclick=function(){pT('修改名称',selEquip.name,function(nv){selEquip.name=nv;refresh();});};document.getElementById('eqPrice').onclick=function(){pN('修改价格',selEquip.price||0,function(nv){selEquip.price=nv;refresh();});};document.getElementById('eqFull').onclick=function(){pN('输入基础属性数值（所有属性将设为该值）',selEquip.params[0]||0,function(nv){for(var i=0;i<pn.length;i++)selEquip.params[i]=nv;refresh();toast('已将所有基础属性设为 '+nv,'success');});};var paramBtns=subC.querySelectorAll('[data-param]');for(var i=0;i<paramBtns.length;i++){(function(btn){btn.onclick=function(){var pi=parseInt(btn.dataset.param);pN('修改 '+pn[pi],selEquip.params[pi]||0,function(nv){selEquip.params[pi]=nv;refresh();});};})(paramBtns[i]);}}else if(curSub==='trait'){if(!selEquip.traits)selEquip.traits=[];var trs=selEquip.traits;var th='<div class="eq-panel"><div class="cheat-row"><span class="cheat-label">特性列表 ('+trs.length+')</span><button class="b pr sm" id="addTrait">添加</button><button class="b tl sm" id="batchSetTraitValue" style="margin-left:8px">批量修改数值</button></div><div class="hint-box" style="font-size:11px;color:#258df4;margin-bottom:8px">✏️ 编辑标准特性，立即生效</div>';if(trs.length){th+='<div class="sr">';for(var i=0;i<trs.length;i++){th+='<div class="trait-row"><span class="trait-desc">'+escH(fmtTr(trs[i]))+'</span><button class="b tl sm" data-ti="'+i+'">改</button><button class="b dn sm" data-td="'+i+'">删</button></div>';}th+='</div>';}else th+='<div class="emp">无特性</div>';th+='</div>';subC.innerHTML=th;document.getElementById('addTrait').onclick=function(){showAddTraitDialog(selEquip,function(){refresh();});};var batchBtn=document.getElementById('batchSetTraitValue');if(batchBtn){batchBtn.onclick=function(){if(trs.length===0){toast('当前装备无特性','warning');return;}pN('批量修改数值（所有特性将设为该值）',trs[0].value,function(nv){for(var i=0;i<trs.length;i++){trs[i].value=nv;}refresh();toast('已修改 '+trs.length+' 个特性的数值','success');});};}var tedit=subC.querySelectorAll('[data-ti]');for(var i=0;i<tedit.length;i++){(function(btn){btn.onclick=function(){var idx=parseInt(btn.dataset.ti);pTE('编辑特性',trs[idx],function(nt){trs[idx]=nt;refresh();});};})(tedit[i]);}var tdel=subC.querySelectorAll('[data-td]');for(var i=0;i<tdel.length;i++){(function(btn){btn.onclick=function(){var idx=parseInt(btn.dataset.td);confirm2('删除该特性？',function(){trs.splice(idx,1);refresh();});};})(tdel[i]);}}else if(curSub==='set'){var tpls=[{name:'攻击强化',desc:'攻击+50% 敏捷+30%',traits:[{code:21,dataId:2,value:1.5},{code:21,dataId:6,value:1.3},{code:22,dataId:2,value:0.5}]},{name:'防御强化',desc:'防御+50% HP+30%',traits:[{code:21,dataId:3,value:1.5},{code:21,dataId:0,value:1.3},{code:22,dataId:0,value:0.5}]},{name:'魔法强化',desc:'魔力+50% MP+30%',traits:[{code:21,dataId:4,value:1.5},{code:21,dataId:1,value:1.3},{code:22,dataId:4,value:0.5}]},{name:'全能强化',desc:'所有参数+50%',traits:(function(){var a=[];for(var i=0;i<pn.length;i++)a.push({code:21,dataId:i,value:1.5});return a;})()},{name:'全属性加算',desc:'所有参数+500',traits:(function(){var a=[];for(var i=0;i<pn.length;i++)a.push({code:22,dataId:i,value:0.5});return a;})()},{name:'眩晕攻击',desc:'攻击时30%概率附加眩晕',traits:[{code:32,dataId:1,value:0.3}]},{name:'睡眠攻击',desc:'攻击时30%概率附加睡眠',traits:[{code:32,dataId:2,value:0.3}]},{name:'麻痹攻击',desc:'攻击时30%概率附加麻痹',traits:[{code:32,dataId:3,value:0.3}]},{name:'中毒攻击',desc:'攻击时40%概率附加中毒',traits:[{code:32,dataId:4,value:0.4}]},{name:'清除特性',desc:'移除全部特性',traits:null,clear:true}];var sh='<div class="eq-panel"><div class="cheat-section-title">套装模板</div><div>当前 '+selEquip.traits.length+' 个特性</div>';for(var i=0;i<tpls.length;i++){var tp=tpls[i];sh+='<div class="set-card" data-tpl="'+i+'"><div class="set-name">'+tp.name+'</div><div class="set-desc">'+tp.desc+'</div>'+(tp.traits?'<div class="set-eff">'+tp.traits.map(function(tr){return fmtTr(tr);}).join(' | ')+'</div>':'')+'</div>';}sh+='</div>';subC.innerHTML=sh;var setCards=subC.querySelectorAll('.set-card');for(var i=0;i<setCards.length;i++){(function(card){card.onclick=function(){var idx=parseInt(card.dataset.tpl);var tp=tpls[idx];if(tp.clear){confirm2('清除所有特性？',function(){selEquip.traits=[];refresh();});}else{confirm2('应用“'+tp.name+'”？',function(){if(!selEquip.traits)selEquip.traits=[];for(var j=0;j<tp.traits.length;j++){var tr=tp.traits[j];selEquip.traits.push({code:tr.code,dataId:tr.dataId,value:tr.value});}refresh();});}};})(setCards[i]);}}}refresh();}function renderItemsPanel(container,type){var data,label;if(type==='item'){data=$dataItems.filter((it,id)=>it&&id>0&&ss(it.name));label='物品';}else if(type==='weapon'){data=$dataWeapons.filter((it,id)=>it&&id>0&&ss(it.name));label='武器';}else{data=$dataArmors.filter((it,id)=>it&&id>0&&ss(it.name));label='防具';}var searchInput=null;var listContainer=null;var selectAllCheckbox=null;function buildStructure(){container.innerHTML='<div style="display:flex; gap:8px; margin-bottom:12px;"><input type="text" id="subItemSearch" placeholder="搜索 '+label+' 名称/ID" style="flex:1;padding:8px;background:#071a31;border:1px solid #2a6da8;color:#fff;border-radius:6px;"><button class="b sm" id="subItemClear">✖</button></div><div class="cheat-row"><label class="cheat-checkbox"><input type="checkbox" id="selectAllItemsCheck"> 全选</label><button class="cheat-btn primary small" id="batchAddQtyBtn">批量添加数量</button><button class="cheat-btn warning small" id="batchDeleteBtn">批量删除选中</button></div><div class="itm-list"></div>';searchInput=document.getElementById('subItemSearch');listContainer=container.querySelector('.itm-list');selectAllCheckbox=document.getElementById('selectAllItemsCheck');if(searchInput){searchInput.addEventListener('focus',()=>{overlay.style.pointerEvents='none';});searchInput.addEventListener('blur',()=>{overlay.style.pointerEvents='auto';});searchInput.addEventListener('keydown',(e)=>{e.stopPropagation();});searchInput.oninput=function(){refreshList(searchInput.value,true);};}var clearBtn=document.getElementById('subItemClear');if(clearBtn){clearBtn.onclick=function(){if(searchInput){searchInput.value='';refreshList('',true);searchInput.focus();}};}if(selectAllCheckbox){selectAllCheckbox.addEventListener('change',function(e){var isChecked=e.target.checked;var checkboxes=listContainer.querySelectorAll('.item-checkbox');for(var i=0;i<checkboxes.length;i++)checkboxes[i].checked=isChecked;});}var batchAddBtn=document.getElementById('batchAddQtyBtn');if(batchAddBtn){batchAddBtn.onclick=function(){var checkboxes=listContainer.querySelectorAll('.item-checkbox:checked');if(checkboxes.length===0){toast('请先选中要添加数量的道具','warning');return;}pN('请输入要增加的数量（正数或负数）',1,function(addNum){if(isNaN(addNum)){toast('请输入有效数字','error');return;}for(var i=0;i<checkboxes.length;i++){var chk=checkboxes[i];var itemId=parseInt(chk.dataset.id);var itemType=chk.dataset.type;var item=null;if(itemType==='item')item=$dataItems[itemId];else if(itemType==='weapon')item=$dataWeapons[itemId];else item=$dataArmors[itemId];if(item){var cur=$gameParty.numItems(item);var newNum=Math.max(0,cur+addNum);window.__tnMenuSetItemAmount($gameParty,item,newNum);}}toast('已为 '+checkboxes.length+' 个道具添加 '+addNum,'success');refreshList(searchInput?searchInput.value:'',true);});};}var batchDelBtn=document.getElementById('batchDeleteBtn');if(batchDelBtn){batchDelBtn.onclick=function(){var checkboxes=listContainer.querySelectorAll('.item-checkbox:checked');if(checkboxes.length===0){toast('请先选中要删除的道具','warning');return;}confirm2('确定要删除选中的 '+checkboxes.length+' 个道具吗？（数量将变为0）',function(){for(var i=0;i<checkboxes.length;i++){var chk=checkboxes[i];var itemId=parseInt(chk.dataset.id);var itemType=chk.dataset.type;var item=null;if(itemType==='item')item=$dataItems[itemId];else if(itemType==='weapon')item=$dataWeapons[itemId];else item=$dataArmors[itemId];if(item){var cur=$gameParty.numItems(item);if(cur>0)window.__tnMenuSetItemAmount($gameParty,item,0);}}toast('已删除 '+checkboxes.length+' 个道具','success');refreshList(searchInput?searchInput.value:'',true);});};}}function refreshList(searchText='',keepScroll=true){if(!listContainer)return;var oldScrollTop=listContainer.scrollTop;var filtered=data;if(searchText){var low=searchText.toLowerCase();filtered=data.filter(it=>it.name.toLowerCase().includes(low)||String(it.id)===low);}var html='';filtered.forEach(it=>{var count=$gameParty.numItems(it);html+='<div class="var-row" style="justify-content:flex-start"><input type="checkbox" class="item-checkbox" data-id="'+it.id+'" data-type="'+type+'"><span style="flex:1;margin-left:8px">['+it.id+'] '+escH(it.name)+'</span><span class="var-val" data-id="'+it.id+'" data-type="'+type+'">'+count+'</span></div>';});listContainer.innerHTML=html;listContainer.querySelectorAll('.var-val').forEach(el=>{el.onclick=(function(elem){return function(){var id=parseInt(elem.dataset.id);var cur=$gameParty.numItems(type==='item'?$dataItems[id]:type==='weapon'?$dataWeapons[id]:$dataArmors[id]);pN('修改数量',cur,function(newNum){var item=type==='item'?$dataItems[id]:type==='weapon'?$dataWeapons[id]:$dataArmors[id];window.__tnMenuSetItemAmount($gameParty,item,newNum);refreshList(searchInput?searchInput.value:'',true);});};})(el);});if(selectAllCheckbox){var allCheckboxes=listContainer.querySelectorAll('.item-checkbox');var allChecked=allCheckboxes.length>0;for(var i=0;i<allCheckboxes.length;i++){if(!allCheckboxes[i].checked){allChecked=false;break;}}selectAllCheckbox.checked=allChecked;}if(keepScroll)listContainer.scrollTop=oldScrollTop;}buildStructure();refreshList('',false);}function renderVariables(container){var vars=[];for(var i=1;i<$dataSystem.variables.length;i++){vars.push({id:i,name:String($dataSystem.variables[i]||'')});}var ft='';container.innerHTML='<div class="sc"><div class="st">游戏变量</div><div class="sf"><input id="varSearch" placeholder="搜索变量..."></div><div class="batch-bar"><input type="checkbox" id="varAll" style="accent-color:var(--a);width:16px;height:16px;cursor:pointer"><span class="lb">全选</span><button class="b sm" id="varDesel">取消全选</button><button class="b pr sm" id="varBatchSet">批量设值</button></div><div id="varList" class="sr" style="max-height:400px"></div><div class="r" style="margin-top:6px;font-size:10px;color:var(--h)"><span id="varInfo"></span></div></div>';var list=document.getElementById('varList'),info=document.getElementById('varInfo'),si=document.getElementById('varSearch');function render(){var fl=vars;if(ft){var kl=ft.toLowerCase();fl=fl.filter(function(v){return v.name.toLowerCase().includes(kl)||String(v.id)===ft;});}var h='';fl.forEach(function(v){h+='<div class="var-row" data-vid="'+v.id+'"><input type="checkbox"><span class="var-nm">['+v.id+'] '+escH(v.name)+'</span><span class="var-val" data-vid="'+v.id+'">'+($gameVariables.value(v.id))+'</span></div>';});list.innerHTML=h;info.textContent='共 '+fl.length;list.querySelectorAll('.var-val').forEach(function(vc){vc.addEventListener('click',function(e){sp(e);var vid=parseInt(vc.dataset.vid);pN('设置变量 #'+vid,$gameVariables.value(vid),function(nv){$gameVariables.setValue(vid,nv);render();toast('变量 '+vid+' = '+nv,'success');});});});}si.addEventListener('input',function(){ft=si.value;render();});document.getElementById('varAll').addEventListener('change',function(){list.querySelectorAll('input[type=checkbox]').forEach(function(cb){cb.checked=true;});});document.getElementById('varDesel').addEventListener('click',function(){list.querySelectorAll('input[type=checkbox]').forEach(function(cb){cb.checked=false;});});document.getElementById('varBatchSet').addEventListener('click',function(){var ids=[];list.querySelectorAll('input[type=checkbox]:checked').forEach(function(cb){var row=cb.closest('.var-row');if(row)ids.push(parseInt(row.dataset.vid));});if(!ids.length){toast('请先选择','warning');return;}pN('批量设值 ('+ids.length+')',0,function(nv){ids.forEach(function(id){$gameVariables.setValue(id,nv);});render();toast('已设置 '+ids.length+' 个变量','success');});});render();}function renderSwitches(container){container.innerHTML='<div class="cheat-section"><div class="cheat-section-title">游戏开关</div><div class="cheat-row" style="flex-wrap:wrap;gap:6px;"><input type="text" id="swSearch" placeholder="搜索开关..." style="flex:1;background:#071a31;border:1px solid #2a6da8;border-radius:40px;padding:8px 16px;color:#f0f0f0"><button class="b sm" id="swClearSearch">✖</button></div><div id="swList" class="sr" style="max-height:400px"></div><div class="cheat-row" style="justify-content:space-between"><span id="swInfo"></span></div></div>';var swListDiv=document.getElementById('swList'),infoSpan=document.getElementById('swInfo'),searchInput=document.getElementById('swSearch'),clearBtn=document.getElementById('swClearSearch');if(searchInput){searchInput.addEventListener('focus',()=>{overlay.style.pointerEvents='none';});searchInput.addEventListener('blur',()=>{overlay.style.pointerEvents='auto';});searchInput.addEventListener('keydown',(e)=>{e.stopPropagation();});}var swNames=[];for(var i=1;i<$dataSystem.switches.length;i++){var n=$dataSystem.switches[i];if(n&&n.trim())swNames.push({id:i,name:n.trim()});}function updateList(){var ft=searchInput.value;var filtered=swNames;if(ft){var low=ft.toLowerCase();filtered=swNames.filter(function(v){return v.name.toLowerCase().includes(low)||String(v.id)===ft;});}var h='';filtered.forEach(function(v){var on=$gameSwitches.value(v.id);h+='<div class="sw-row" data-sid="'+v.id+'"><div class="sw-info"><div class="sw-name">['+v.id+'] '+escH(v.name)+'</div></div><div class="switch'+(on?' on':'')+'"><span class="switch-knob"></span></div></div>';});swListDiv.innerHTML=h||'<div class="emp">无匹配开关</div>';infoSpan.textContent='共 '+filtered.length;swListDiv.querySelectorAll('.sw-row').forEach(function(row){row.addEventListener('click',function(e){e.stopPropagation();var sid=parseInt(row.dataset.sid);var nv=!$gameSwitches.value(sid);$gameSwitches.setValue(sid,nv);row.querySelector('.switch').classList.toggle('on',nv);toast('开关 '+sid+' 已'+(nv?'开启':'关闭'),'info');});});}searchInput.addEventListener('input',updateList);clearBtn.onclick=function(){searchInput.value='';updateList();};updateList();}function renderSearchAdd(container){container.innerHTML='<div style="display:flex; justify-content:center; align-items:center; gap:8px; flex-wrap:wrap; margin-bottom:12px;"><input id="cheatSearchInput" placeholder="搜索物品/武器/防具/变量/开关，或输入 [物品] [武器] [防具] [变量] [开关] 显示全部分类" style="flex:1; min-width:200px; max-width:400px; padding:10px; background:#071a31; border:1px solid #21598d; color:#fff; border-radius:6px;"><button id="clearSearchBtn" class="cheat-btn" style="padding:10px 16px;">清空</button></div><div class="cheat-search-results" id="searchResults"></div>';const searchInput=document.getElementById('cheatSearchInput');const resultsDiv=document.getElementById('searchResults');const clearBtn=document.getElementById('clearSearchBtn');searchInput.addEventListener('focus',()=>{overlay.style.pointerEvents='none';});searchInput.addEventListener('blur',()=>{overlay.style.pointerEvents='auto';});searchInput.addEventListener('keydown',(e)=>{e.stopPropagation();});const performSearch=()=>{const kw=searchInput.value.trim().toLowerCase();if(kw===''){resultsDiv.innerHTML='';return;}const categoryMap={'物品':'item','武器':'weapon','防具':'armor','变量':'variable','开关':'switch'};let forceCategory=categoryMap[kw]||null;resultsDiv.innerHTML='';const addResult=(id,name,type,getter,setter,isSwitch)=>{if(forceCategory){if((forceCategory==='item'&&type!=='物品')||(forceCategory==='weapon'&&type!=='武器')||(forceCategory==='armor'&&type!=='防具')||(forceCategory==='variable'&&type!=='变量')||(forceCategory==='switch'&&type!=='开关'))return;}else{if(!name.toLowerCase().includes(kw)&&String(id)!==kw)return;}const div=document.createElement('div');div.className='cheat-search-item';const nameSpan=document.createElement('span');nameSpan.className='cheat-search-item-name';nameSpan.textContent='['+type+'] '+name+' (ID:'+id+')';div.appendChild(nameSpan);if(isSwitch){const switchSpan=document.createElement('span');switchSpan.className='switch'+(getter()?' on':'');switchSpan.onclick=()=>{setter(!getter());switchSpan.classList.toggle('on');};div.appendChild(switchSpan);}else{const valSpan=document.createElement('span');valSpan.className='cheat-search-item-value';valSpan.textContent=getter();valSpan.onclick=()=>{pN('修改 '+name,getter(),(newVal)=>{setter(newVal);valSpan.textContent=newVal;});};div.appendChild(valSpan);}resultsDiv.appendChild(div);};$dataItems.forEach((i,id)=>i&&i.name&&addResult(id,i.name,'物品',()=>$gameParty.numItems(i),v=>window.__tnMenuSetItemAmount($gameParty,i,v),false));$dataWeapons.forEach((w,id)=>w&&w.name&&addResult(id,w.name,'武器',()=>$gameParty.numItems(w),v=>window.__tnMenuSetItemAmount($gameParty,w,v),false));$dataArmors.forEach((a,id)=>a&&a.name&&addResult(id,a.name,'防具',()=>$gameParty.numItems(a),v=>window.__tnMenuSetItemAmount($gameParty,a,v),false));$dataSystem.variables.forEach((name,id)=>id>0&&name&&addResult(id,name,'变量',()=>$gameVariables.value(id),v=>$gameVariables.setValue(id,v),false));$dataSystem.switches.forEach((name,id)=>id>0&&name&&addResult(id,name,'开关',()=>$gameSwitches.value(id),v=>$gameSwitches.setValue(id,v),true));};searchInput.oninput=performSearch;if(clearBtn)clearBtn.onclick=()=>{searchInput.value='';resultsDiv.innerHTML='';};}function renderConsolidatedAddPage(container){container.innerHTML='<div class="add-sub-tabs"><div class="add-sub-tab active" data-sub="item">物品</div><div class="add-sub-tab" data-sub="weapon">武器</div><div class="add-sub-tab" data-sub="armor">防具</div><div class="add-sub-tab" data-sub="variable">变量</div><div class="add-sub-tab" data-sub="switch">开关</div><div class="add-sub-tab" data-sub="search">全局搜索</div></div><div id="addSubContainer" class="add-panel"></div>';const subContainer=document.getElementById('addSubContainer');function switchTo(sub){document.querySelectorAll('.add-sub-tab').forEach(tab=>tab.classList.remove('active'));document.querySelector(`.add-sub-tab[data-sub="${sub}"]`).classList.add('active');if(sub==='item')renderItemsPanel(subContainer,'item');else if(sub==='weapon')renderItemsPanel(subContainer,'weapon');else if(sub==='armor')renderItemsPanel(subContainer,'armor');else if(sub==='variable')renderVariables(subContainer);else if(sub==='switch')renderSwitches(subContainer);else if(sub==='search')renderSearchAdd(subContainer);}document.querySelectorAll('.add-sub-tab').forEach(tab=>{tab.addEventListener('click',()=>{switchTo(tab.dataset.sub);});});switchTo('item');}var floatBtn=document.createElement('div');floatBtn.id='cheatFloatBtn';floatBtn.innerHTML='<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M18.244 2.25h3.308l-7.227 8.26 8.502 11.24H16.17l-5.214-6.817L4.99 21.75H1.68l7.73-8.835L1.254 2.25H8.08l4.713 6.231zm-1.161 17.52h1.833L7.084 4.126H5.117z"/></svg>';window.__mhookFloatIcon='<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M18.244 2.25h3.308l-7.227 8.26 8.502 11.24H16.17l-5.214-6.817L4.99 21.75H1.68l7.73-8.835L1.254 2.25H8.08l4.713 6.231zm-1.161 17.52h1.833L7.084 4.126H5.117z"/></svg>';if(Cheat_Menu.hideFloatBtn)floatBtn.style.opacity='0';document.body.appendChild(floatBtn);var overlay=document.createElement('div');overlay.id='cheatOverlay';document.body.appendChild(overlay);var menu=document.createElement('div');menu.id='cheatMainMenu';menu.innerHTML='<div class="cheat-title-bar"><span>同能通用功能菜单夏糜版</span><button id="cheatCloseBtn">✕</button></div><div class="cheat-tabs"><button class="cheat-tab" data-tab="player">角色</button><button class="cheat-tab" data-tab="skills">技能</button><button class="cheat-tab" data-tab="equipment">装备</button><button class="cheat-tab" data-tab="teleport">传送</button><button class="cheat-tab" data-tab="search">添加</button><button class="cheat-tab" data-tab="other">多功能</button><button class="cheat-tab" data-tab="teammates">队友</button></div><div class="cheat-content" id="cheatContent"></div>';document.body.appendChild(menu);overlay.addEventListener('touchstart',(e)=>{e.preventDefault();e.stopPropagation();},{passive:false});overlay.addEventListener('touchmove',(e)=>{e.preventDefault();e.stopPropagation();},{passive:false});menu.addEventListener('touchstart',(e)=>{e.stopPropagation();},{passive:true});menu.addEventListener('touchmove',(e)=>{e.stopPropagation();},{passive:true});function getMapName(mapId){if(!$dataMapInfos||!$dataMapInfos[mapId])return'未知地图';return $dataMapInfos[mapId].name||'未知地图';}function renderContent(tabId){const container=document.getElementById('cheatContent');Cheat_Menu.currentTab=tabId;if(tabId==='player'){const actors=$gameActors._data.filter(a=>a).map(a=>'<option value="'+a.actorId()+'">'+a.name()+'</option>').join('');container.innerHTML='<div class="cheat-section"><div class="cheat-section-title">上帝模式</div><div class="cheat-row"><select class="cheat-select" id="godActorSelect">'+actors+'</select><button class="cheat-btn" id="toggleGodBtn">开启/关闭</button></div></div><div class="cheat-section"><div class="cheat-section-title">经验值</div><div class="cheat-row"><select class="cheat-select" id="expActorSelect">'+actors+'</select><button class="cheat-btn" id="giveExpBtn">增加经验</button></div></div><div class="cheat-section"><div class="cheat-section-title">属性加成</div><div class="cheat-row"><select class="cheat-select" id="statActorSelect">'+actors+'</select><select class="cheat-select" id="statTypeSelect">'+window.__HUAMEI_PARAM_NAMES.filter((p,i)=>!p.includes('命中')&&!p.includes('闪避')&&!p.includes('回避')).map((p,i)=>'<option value="'+i+'">'+p+'</option>').join('')+'</select><button class="cheat-btn" id="addStatBtn">增加属性</button></div></div><div class="cheat-section"><div class="cheat-section-title">金币</div><div class="cheat-row"><button class="cheat-btn" id="addGoldBtn">增加金币</button></div></div><div class="cheat-section"><div class="cheat-section-title">队伍生命值</div><div class="cheat-row"><button class="cheat-btn" id="partyHp0Alive">存活者HP=0</button><button class="cheat-btn" id="partyHp1Alive">存活者HP=1</button><button class="cheat-btn" id="partyFullAlive">存活者满血</button></div><div class="cheat-row"><button class="cheat-btn" id="partyHp0All">全员HP=0</button><button class="cheat-btn" id="partyHp1All">全员HP=1</button><button class="cheat-btn" id="partyFullAll">全员满血</button></div></div><div class="cheat-section"><div class="cheat-section-title">队伍魔法值</div><div class="cheat-row"><button class="cheat-btn" id="partyMp0Alive">存活者MP=0</button><button class="cheat-btn" id="partyMpFullAlive">存活者满MP</button><button class="cheat-btn" id="partyMp0All">全员MP=0</button><button class="cheat-btn" id="partyMpFullAll">全员满MP</button></div></div><div class="cheat-section"><div class="cheat-section-title">队伍技力值</div><div class="cheat-row"><button class="cheat-btn" id="partyTp0Alive">存活者TP=0</button><button class="cheat-btn" id="partyTpFullAlive">存活者满TP</button><button class="cheat-btn" id="partyTp0All">全员TP=0</button><button class="cheat-btn" id="partyTpFullAll">全员满TP</button></div></div><div class="cheat-section"><div class="cheat-section-title">敌人控制</div><div class="cheat-row"><button class="cheat-btn" id="enemyHp0Alive">存活敌人HP=0</button><button class="cheat-btn" id="enemyHp1Alive">存活敌人HP=1</button><button class="cheat-btn" id="enemyHp0All">全体敌人HP=0</button><button class="cheat-btn" id="enemyHp1All">全体敌人HP=1</button></div></div><div class="cheat-section"><div class="cheat-section-title">队伍状态</div><button class="cheat-btn" id="clearPartyStatesBtn">清除队伍全部状态</button></div>';document.getElementById('toggleGodBtn').onclick=function(){var id=parseInt(document.getElementById('godActorSelect').value);var actor=$gameActors.actor(id);if(actor.god_mode)Cheat_Menu.god_mode_off(actor);else Cheat_Menu.god_mode(actor);toast(actor.name()+(actor.god_mode?' 已开启上帝模式':' 已关闭上帝模式'),'info');};document.getElementById('giveExpBtn').onclick=()=>{const id=parseInt(document.getElementById('expActorSelect').value);const actor=$gameActors.actor(id);if(!actor)return;pN('输入经验值数量',1000,(amt)=>Cheat_Menu.giveExp(actor,amt));};document.getElementById('addStatBtn').onclick=()=>{const id=parseInt(document.getElementById('statActorSelect').value);const stat=parseInt(document.getElementById('statTypeSelect').value);const actor=$gameActors.actor(id);if(!actor)return;pN('输入属性增加值',10,(amt)=>actor.addParam(stat,amt));};document.getElementById('addGoldBtn').onclick=()=>{pN('输入金币数量',1000,(amt)=>Cheat_Menu.giveGold(amt));};document.getElementById('partyHp0Alive').onclick=()=>Cheat_Menu.setPartyHp(0,true);document.getElementById('partyHp1Alive').onclick=()=>Cheat_Menu.setPartyHp(1,true);document.getElementById('partyFullAlive').onclick=()=>Cheat_Menu.recoverPartyFull(true);document.getElementById('partyHp0All').onclick=()=>Cheat_Menu.setPartyHp(0,false);document.getElementById('partyHp1All').onclick=()=>Cheat_Menu.setPartyHp(1,false);document.getElementById('partyFullAll').onclick=()=>Cheat_Menu.recoverPartyFull(false);document.getElementById('partyMp0Alive').onclick=()=>Cheat_Menu.setPartyMp(0,true);document.getElementById('partyMpFullAlive').onclick=()=>Cheat_Menu.recoverPartyFull(true);document.getElementById('partyMp0All').onclick=()=>Cheat_Menu.setPartyMp(0,false);document.getElementById('partyMpFullAll').onclick=()=>Cheat_Menu.recoverPartyFull(false);document.getElementById('partyTp0Alive').onclick=()=>Cheat_Menu.setPartyTp(0,true);document.getElementById('partyTpFullAlive').onclick=()=>Cheat_Menu.recoverPartyFull(true);document.getElementById('partyTp0All').onclick=()=>Cheat_Menu.setPartyTp(0,false);document.getElementById('partyTpFullAll').onclick=()=>Cheat_Menu.recoverPartyFull(false);document.getElementById('enemyHp0Alive').onclick=()=>Cheat_Menu.setEnemyHp(0,true);document.getElementById('enemyHp1Alive').onclick=()=>Cheat_Menu.setEnemyHp(1,true);document.getElementById('enemyHp0All').onclick=()=>Cheat_Menu.setEnemyHp(0,false);document.getElementById('enemyHp1All').onclick=()=>Cheat_Menu.setEnemyHp(1,false);document.getElementById('clearPartyStatesBtn').onclick=()=>Cheat_Menu.clearPartyStates();}else if(tabId==='skills'){const actors=$gameActors._data.filter(a=>a).map(a=>'<option value="'+a.actorId()+'">'+a.name()+'</option>').join('');container.innerHTML='<div class="cheat-section"><div class="cheat-section-title">技能管理</div><div class="cheat-row"><select class="cheat-select" id="skillActorSelect">'+actors+'</select></div><div style="display:flex;margin-bottom:8px;"><button class="cheat-btn small" id="skillLearnTab" style="flex:1;border-radius:4px 0 0 4px;">学习技能</button><button class="cheat-btn small" id="skillForgetTab" style="flex:1;border-radius:0 4px 4px 0;background:#071a31;">遗忘技能</button></div><div id="skillPanelContainer"></div></div>';const actorSelect=document.getElementById('skillActorSelect');const panelDiv=document.getElementById('skillPanelContainer');let currentMode='learn';let currentCat='all';let skillFilterText='';const learnTab=document.getElementById('skillLearnTab');const forgetTab=document.getElementById('skillForgetTab');const refreshPanel=()=>{const actorId=parseInt(actorSelect.value);const actor=$gameActors.actor(actorId);if(!actor)return;if(currentMode==='learn'){learnTab.style.background='#3a3a3a';forgetTab.style.background='#071a31';let html='<div class="skill-filter"><input id="skillSearchInput" placeholder="搜索技能名称或ID"><button class="cheat-btn small" id="clearSkillSearch">清除</button></div>';html+='<div class="skill-category-tabs"><div class="skill-cat-tab active" data-cat="all">全部</div><div class="skill-cat-tab" data-cat="active">主动</div><div class="skill-cat-tab" data-cat="passive">被动</div></div>';html+='<div class="skill-list" id="skillListContainer"></div>';html+='<div class="cheat-row" style="justify-content:space-between;margin-top:8px;"><button class="cheat-btn" id="selectAllVisibleSkills">全选当前</button><button class="cheat-btn" id="deselectAllSkills">取消全选</button><button class="cheat-btn primary" id="learnSelectedSkillsBtn">学习选中</button></div>';panelDiv.innerHTML=html;const searchInput=document.getElementById('skillSearchInput');const skillListDiv=document.getElementById('skillListContainer');searchInput.addEventListener('focus',()=>{overlay.style.pointerEvents='none';});searchInput.addEventListener('blur',()=>{overlay.style.pointerEvents='auto';});searchInput.addEventListener('keydown',(e)=>{e.stopPropagation();});const refreshList=()=>{let skills=$dataSkills.filter((s,id)=>s&&id>0);if(currentCat==='active')skills=skills.filter(s=>s.occasion===0||s.occasion===1);else if(currentCat==='passive')skills=skills.filter(s=>s.occasion===2||s.occasion===3);const kw=skillFilterText.toLowerCase();if(kw)skills=skills.filter(s=>s.name.toLowerCase().includes(kw)||String(s.id)===kw);const learned=actor._skills||[];skillListDiv.innerHTML=skills.map(s=>'<div class="skill-checkbox-item"><input type="checkbox" value="'+s.id+'" '+(learned.includes(s.id)?'checked disabled':'')+'><div style="flex:1;"><div>['+s.id+'] '+s.name+'</div><div class="skill-desc">'+(s.description||'')+'</div></div><span style="color:#888;font-size:11px;">'+(s.occasion===0||s.occasion===1?'主动':'被动')+'</span></div>').join('')||'<div style="padding:8px;text-align:center;">无技能</div>';};searchInput.oninput=()=>{skillFilterText=searchInput.value;refreshList();};document.getElementById('clearSkillSearch').onclick=()=>{searchInput.value='';skillFilterText='';refreshList();};document.querySelectorAll('.skill-cat-tab').forEach(tab=>{tab.onclick=()=>{document.querySelectorAll('.skill-cat-tab').forEach(t=>t.classList.remove('active'));tab.classList.add('active');currentCat=tab.dataset.cat;refreshList();};});document.getElementById('selectAllVisibleSkills').onclick=()=>{skillListDiv.querySelectorAll('input[type="checkbox"]:not(:disabled)').forEach(cb=>cb.checked=true);};document.getElementById('deselectAllSkills').onclick=()=>{skillListDiv.querySelectorAll('input[type="checkbox"]:not(:disabled)').forEach(cb=>cb.checked=false);};document.getElementById('learnSelectedSkillsBtn').onclick=()=>{const checkboxes=skillListDiv.querySelectorAll('input[type="checkbox"]:checked:not(:disabled)');let count=0;checkboxes.forEach(cb=>{const skillId=parseInt(cb.value);if(!actor.isLearnedSkill(skillId)){actor.learnSkill(skillId);count++;}});if(count>0)toast('已学习 '+count+' 个技能','success');refreshList();};refreshList();}else{learnTab.style.background='#071a31';forgetTab.style.background='#3a3a3a';const learnedSkills=actor._skills.map(id=>$dataSkills[id]).filter(s=>s);let html='<div class="skill-filter"><input id="forgetSearchInput" placeholder="搜索已学技能"></div>';html+='<div class="skill-list" id="forgetListContainer"></div>';html+='<div class="cheat-row" style="justify-content:space-between;margin-top:8px;"><button class="cheat-btn" id="selectAllForget">全选</button><button class="cheat-btn" id="deselectAllForget">取消全选</button><button class="cheat-btn warning" id="forgetSelectedBtn">遗忘选中</button></div>';panelDiv.innerHTML=html;const forgetSearch=document.getElementById('forgetSearchInput');const forgetListDiv=document.getElementById('forgetListContainer');forgetSearch.addEventListener('focus',()=>{overlay.style.pointerEvents='none';});forgetSearch.addEventListener('blur',()=>{overlay.style.pointerEvents='auto';});forgetSearch.addEventListener('keydown',(e)=>{e.stopPropagation();});const refreshForget=()=>{const kw=forgetSearch.value.trim().toLowerCase();let filtered=learnedSkills.filter(s=>!kw||s.name.toLowerCase().includes(kw)||String(s.id)===kw);forgetListDiv.innerHTML=filtered.map(s=>'<div class="skill-checkbox-item"><input type="checkbox" value="'+s.id+'"><div style="flex:1;"><div>['+s.id+'] '+s.name+'</div><div class="skill-desc">'+(s.description||'')+'</div></div></div>').join('')||'<div style="padding:8px;text-align:center;">无已学技能</div>';};forgetSearch.oninput=refreshForget;document.getElementById('selectAllForget').onclick=()=>{forgetListDiv.querySelectorAll('input[type="checkbox"]').forEach(cb=>cb.checked=true);};document.getElementById('deselectAllForget').onclick=()=>{forgetListDiv.querySelectorAll('input[type="checkbox"]').forEach(cb=>cb.checked=false);};document.getElementById('forgetSelectedBtn').onclick=()=>{const checkboxes=forgetListDiv.querySelectorAll('input[type="checkbox"]:checked');let count=0;checkboxes.forEach(cb=>{const skillId=parseInt(cb.value);if(actor.isLearnedSkill(skillId)){actor.forgetSkill(skillId);count++;}});if(count>0)toast('已移除 '+count+' 个技能','success');refreshForget();};refreshForget();}};actorSelect.onchange=refreshPanel;learnTab.onclick=()=>{currentMode='learn';refreshPanel();};forgetTab.onclick=()=>{currentMode='forget';refreshPanel();};refreshPanel();}else if(tabId==='equipment'){renderEquipment(container);}else if(tabId==='teleport'){const maps=Object.entries($dataMapInfos).filter(([id,info])=>info).map(([id,info])=>'<option value="'+id+'">'+id+': '+info.name+'</option>').join('');let slotsHtml='';for(let i=0;i<10;i++){let p=Cheat_Menu.savedPositions[i]||{mapId:-1,x:-1,y:-1};let display=p.mapId===-1?'空':p.mapId+' ('+getMapName(p.mapId)+') '+p.x+','+p.y;slotsHtml+='<div class="cheat-row"><span>槽位 '+(i+1)+':</span><span id="posSlot'+i+'">'+display+'</span><button class="cheat-btn small" data-save-slot="'+i+'">保存</button><button class="cheat-btn small" data-recall-slot="'+i+'">读取</button></div>';}container.innerHTML='<div class="cheat-section"><div class="cheat-section-title">当前位置</div><div>地图ID: '+$gameMap.mapId()+' ('+getMapName($gameMap.mapId())+')</div><div>坐标: ('+$gamePlayer.x+', '+$gamePlayer.y+')</div></div><div class="cheat-section"><div class="cheat-section-title">直接传送</div><div class="cheat-row"><select class="cheat-select" id="teleportMap">'+maps+'</select></div><div class="cheat-row"><button class="cheat-btn primary" id="doTeleportCenterBtn">⭐ 传送到地图中心</button></div></div><div class="cheat-section"><div class="cheat-section-title">保存/读取位置</div>'+slotsHtml+'</div>';document.getElementById('doTeleportCenterBtn').onclick=()=>{const map=parseInt(document.getElementById('teleportMap').value);if(!$dataMapInfos||!$dataMapInfos[map]){toast('地图 '+map+' 不存在！','error');return;}Cheat_Menu.teleport(map,0,0);toast('正在传送到地图 '+map+' 中心...','info');};for(let i=0;i<10;i++){let saveBtn=document.querySelector(`[data-save-slot="${i}"]`);let recallBtn=document.querySelector(`[data-recall-slot="${i}"]`);if(saveBtn)saveBtn.onclick=()=>Cheat_Menu.savePosition(i);if(recallBtn)recallBtn.onclick=()=>Cheat_Menu.recallPosition(i);}}else if(tabId==='search'){renderConsolidatedAddPage(container);}else if(tabId==='other'){const currentMultiplier=Cheat_Menu.moveSpeedMultiplier;if(Cheat_Menu.weaponExpRate===undefined)Cheat_Menu.weaponExpRate=1;applyWeaponExpRate(Cheat_Menu.weaponExpRate);container.innerHTML='<div class="cheat-section"><div class="cheat-section-title">移动</div><div class="cheat-row"><label class="cheat-checkbox"><input type="checkbox" id="noClipCheck"> 穿墙模式</label></div><div class="cheat-row"><span>移动速度倍率:</span><span class="cheat-value" id="moveSpeedMultVal">'+currentMultiplier+'</span><button class="cheat-btn small" id="setMoveSpeedMultBtn">设置倍率</button><span class="cheat-label" style="font-size:11px;">(1.0为正常速度，无上限)</span></div></div><div class="cheat-section"><div class="cheat-section-title">战斗辅助</div><label class="cheat-checkbox"><input type="checkbox" id="noEncounterCheck"> 不遇敌</label><label class="cheat-checkbox"><input type="checkbox" id="infiniteGoldCheck"> 货币不减反增</label><label class="cheat-checkbox"><input type="checkbox" id="infiniteItemsCheck"> 物品不减反增</label><label class="cheat-checkbox"><input type="checkbox" id="invincibleCheck"> 无敌</label><label class="cheat-checkbox"><input type="checkbox" id="infiniteMpCheck"> 无限MP</label><label class="cheat-checkbox"><input type="checkbox" id="infiniteTpCheck"> 无限TP</label><label class="cheat-checkbox"><input type="checkbox" id="physKillCheck"> 物理秒杀</label><label class="cheat-checkbox"><input type="checkbox" id="magicKillCheck"> 魔法秒杀</label><label class="cheat-checkbox"><input type="checkbox" id="dropRateBoostCheck"> 高爆率</label><label class="cheat-checkbox"><input type="checkbox" id="autoBattleCheck"> 自动战斗</label><div class="cheat-row"><button class="cheat-btn" id="instantWinBtn">一键胜利</button><span class="cheat-label" style="font-size:11px;">(战斗中直接获胜并获取掉落)</span></div><div class="cheat-row"><span>掉落数量倍率:</span><span class="cheat-value" id="dropMultiplierVal">'+Cheat_Menu.dropRateMultiplier+'</span><button class="cheat-btn small" id="setDropMultiplierBtn">设置</button><span class="cheat-label" style="font-size:11px;">(物品/武器/防具数量×N)</span></div></div><div class="cheat-section"><div class="cheat-section-title">经验倍率 (武器特性)</div><div class="cheat-row"><span>当前倍率: </span><span id="weaponExpRateVal" class="cheat-value">'+Cheat_Menu.weaponExpRate+'</span><button class="cheat-btn" id="setWeaponExpRateBtn">设置倍率</button><span class="cheat-label" style="font-size:11px;">(对已装备的武器添加经验倍率, 无上限)</span></div></div><div class="cheat-section"><div class="cheat-section-title">战斗加速</div><div class="cheat-row"><span>当前倍率: </span><span id="battleSpeedVal" class="cheat-value">'+Cheat_Menu.battleSpeed.toFixed(2)+'</span><button class="cheat-btn" id="setBattleSpeedBtn">设置倍率</button><span class="cheat-label" style="font-size:11px;">(0.5慢动作，≥1加速，无上限)</span></div></div><div class="cheat-section"><div class="cheat-section-title">便捷工具</div><div class="cheat-row"><button class="cheat-btn" id="sellAllBtn">一键出售(不可出售和已装备除外)</button></div><div class="cheat-row"><label class="cheat-checkbox"><input type="checkbox" id="hideFloatBtnCheck"> 隐藏悬浮按钮（隐藏后仍可点击原位置打开菜单）</label></div></div><div class="cheat-section"><div class="cheat-section-title">实用功能</div><div class="cheat-row"><button class="cheat-btn" id="clearFogBtn">清除迷雾</button><button class="cheat-btn" id="unlockCGBtn">CG全开</button></div></div><div class="cheat-section"><div class="cheat-section-title">调试</div><div class="cheat-row"><button class="cheat-btn" id="openConsoleBtn">打开控制台(F8)</button><button class="cheat-btn" id="openDebugBtn">打开变量/开关调试(F9)</button></div><div class="cheat-row"><button class="cheat-btn" id="openSaveBtn">保存存档</button><button class="cheat-btn" id="openLoadBtn">读取存档</button></div></div>';document.getElementById('noClipCheck').checked=Cheat_Menu.noClip;document.getElementById('noEncounterCheck').checked=Cheat_Menu.noEncounter;document.getElementById('infiniteGoldCheck').checked=Cheat_Menu.infiniteGold;document.getElementById('infiniteItemsCheck').checked=Cheat_Menu.infiniteItems;document.getElementById('invincibleCheck').checked=Cheat_Menu.invincible;document.getElementById('infiniteMpCheck').checked=Cheat_Menu.infiniteMp;document.getElementById('infiniteTpCheck').checked=Cheat_Menu.infiniteTp;document.getElementById('physKillCheck').checked=Cheat_Menu.physKill;document.getElementById('magicKillCheck').checked=Cheat_Menu.magicKill;document.getElementById('dropRateBoostCheck').checked=Cheat_Menu.dropRateBoost;document.getElementById('autoBattleCheck').checked=Cheat_Menu.autoBattle;document.getElementById('noClipCheck').onchange=e=>Cheat_Menu.noClip=e.target.checked;document.getElementById('noEncounterCheck').onchange=e=>Cheat_Menu.noEncounter=e.target.checked;document.getElementById('infiniteGoldCheck').onchange=e=>Cheat_Menu.infiniteGold=e.target.checked;document.getElementById('infiniteItemsCheck').onchange=e=>Cheat_Menu.infiniteItems=e.target.checked;document.getElementById('invincibleCheck').onchange=e=>Cheat_Menu.invincible=e.target.checked;document.getElementById('infiniteMpCheck').onchange=e=>Cheat_Menu.infiniteMp=e.target.checked;document.getElementById('infiniteTpCheck').onchange=e=>Cheat_Menu.infiniteTp=e.target.checked;document.getElementById('physKillCheck').onchange=e=>Cheat_Menu.physKill=e.target.checked;document.getElementById('magicKillCheck').onchange=e=>Cheat_Menu.magicKill=e.target.checked;document.getElementById('dropRateBoostCheck').onchange=e=>Cheat_Menu.dropRateBoost=e.target.checked;document.getElementById('autoBattleCheck').onchange=e=>Cheat_Menu.autoBattle=e.target.checked;document.getElementById('instantWinBtn').onclick=()=>Cheat_Menu.instantWin();document.getElementById('setMoveSpeedMultBtn').onclick=()=>{pN('设置移动速度倍率 (1.0为正常速度，支持小数，无上限)',Cheat_Menu.moveSpeedMultiplier,(val)=>{if(val>0){Cheat_Menu.moveSpeedMultiplier=val;document.getElementById('moveSpeedMultVal').innerText=val;}else{toast('请输入大于0的数字','error');}});};document.getElementById('setBattleSpeedBtn').onclick=()=>{pN('设置战斗速度倍率 (支持小数，如0.5, 2, 10)',Cheat_Menu.battleSpeed,(val)=>{if(val>0){Cheat_Menu.battleSpeed=val;document.getElementById('battleSpeedVal').innerText=val.toFixed(2);}else{toast('请输入大于0的数字','error');}});};document.getElementById('setWeaponExpRateBtn').onclick=()=>{pN('设置经验倍率 (最低1倍，无上限，将对当前所有队员装备的武器添加该特性)', Cheat_Menu.weaponExpRate, (val)=>{if(val>=1){Cheat_Menu.weaponExpRate=val;applyWeaponExpRate(val);document.getElementById('weaponExpRateVal').innerText=val;toast('经验倍率已设置为'+val+'倍，已更新武器特性','success');}else{toast('请输入≥1的数字','error');}});};document.getElementById('openConsoleBtn').onclick=()=>{try{require('nw.gui').Window.get().showDevTools();}catch(e){SceneManager.showDevTools&&SceneManager.showDevTools();}};document.getElementById('openDebugBtn').onclick=()=>{if(SceneManager._scene&&SceneManager._scene.constructor.name==='Scene_Map'){SceneManager.push(Scene_Debug);}};document.getElementById('openSaveBtn').onclick=()=>{if(SceneManager._scene)SceneManager.push(Scene_Save);};document.getElementById('openLoadBtn').onclick=()=>{if(SceneManager._scene)SceneManager.push(Scene_Load);};document.getElementById('setDropMultiplierBtn').onclick=()=>{pN('设置掉落数量倍率 (例如2=双倍, 100=100倍, 支持小数)',Cheat_Menu.dropRateMultiplier,(val)=>{if(val!==null&&!isNaN(val)&&val>=0){Cheat_Menu.dropRateMultiplier=val;document.getElementById('dropMultiplierVal').innerText=val;}else{toast('请输入正数或0','error');}});};document.getElementById('sellAllBtn').onclick=()=>Cheat_Menu.sellAllSellableItems();const hideFloatCheck=document.getElementById('hideFloatBtnCheck');if(hideFloatCheck){hideFloatCheck.checked=Cheat_Menu.hideFloatBtn;hideFloatCheck.onchange=e=>{Cheat_Menu.hideFloatBtn=e.target.checked;if(Cheat_Menu.hideFloatBtn)floatBtn.style.opacity='0';else floatBtn.style.opacity='1';};}document.getElementById('clearFogBtn').onclick=function(){try{if(typeof $gameMap.clearFog==='function'){$gameMap.clearFog();toast('迷雾已清除','success');}else toast('当前游戏不支持迷雾系统','warning');}catch(e){toast('操作失败','error');}};document.getElementById('unlockCGBtn').onclick=function(){try{if(typeof $gameSystem._cgFlags!='undefined'){$gameSystem._cgFlags={};toast('CG已全解锁','success');}else toast('当前游戏不支持CG系统','warning');}catch(e){toast('操作失败','error');}};} else if(tabId==='teammates'){function renderTeammates(){let currentMembers=$gameParty._actors.map(id=>$gameActors.actor(id)).filter(a=>a);let allActors=[];for(let i=1;i<$dataActors.length;i++){if($dataActors[i]&&!$gameParty._actors.includes(i))allActors.push({id:i,name:$dataActors[i].name});}let html='<div class="cheat-section"><div class="cheat-section-title">队伍作弊增强</div><div class="cheat-row"><label class="cheat-checkbox"><input type="checkbox" id="unlimitedPartyCheck"> 队友加入队伍无上限</label></div><div class="cheat-row"><label class="cheat-checkbox"><input type="checkbox" id="unlimitedBattleCheck"> 战斗队友最多8人（开启后最多8人同时上场）</label></div></div><div class="cheat-section"><div class="cheat-section-title">当前队伍成员</div>';if(currentMembers.length===0)html+='<div>队伍为空</div>';else{currentMembers.forEach(actor=>{html+='<div class="cheat-row"><span>'+actor.name()+' (Lv.'+actor.level+')</span><button class="cheat-btn small" data-leave="'+actor.actorId()+'">离队</button><button class="cheat-btn small" data-init="'+actor.actorId()+'">初始化</button></div>';});}html+='</div><div class="cheat-section"><div class="cheat-section-title">未加入的角色</div>';if(allActors.length===0)html+='<div>全部角色已在队伍中</div>';else{allActors.forEach(actor=>{html+='<div class="cheat-row"><span>'+actor.name+' (ID:'+actor.id+')</span><button class="cheat-btn small" data-join="'+actor.id+'">加入队伍</button><button class="cheat-btn small" data-init="'+actor.id+'">初始化</button></div>';});}html+='</div>';container.innerHTML=html;let unlimitedPartyCheck=document.getElementById('unlimitedPartyCheck');let unlimitedBattleCheck=document.getElementById('unlimitedBattleCheck');if(unlimitedPartyCheck){unlimitedPartyCheck.checked=Cheat_Menu.unlimitedPartyMembers;unlimitedPartyCheck.onchange=e=>{Cheat_Menu.unlimitedPartyMembers=e.target.checked;toast('队伍人数限制已'+(Cheat_Menu.unlimitedPartyMembers?'解除':'恢复'),'info');};}if(unlimitedBattleCheck){unlimitedBattleCheck.checked=Cheat_Menu.unlimitedBattleMembers;unlimitedBattleCheck.onchange=e=>{Cheat_Menu.unlimitedBattleMembers=e.target.checked;toast('战斗队友上限已'+(Cheat_Menu.unlimitedBattleMembers?'设为8人':'恢复默认'),'info');};}document.querySelectorAll('[data-leave]').forEach(btn=>{btn.onclick=()=>{let id=parseInt(btn.dataset.leave);if($gameParty._actors.length===1){toast('队伍至少需要保留一名队员','warning');return;}$gameParty.removeActor(id);renderTeammates();};});document.querySelectorAll('[data-join]').forEach(btn=>{btn.onclick=()=>{let id=parseInt(btn.dataset.join);if($gameParty._actors.includes(id)){toast('已在队伍中','warning');return;}$gameParty.addActor(id);renderTeammates();};});document.querySelectorAll('[data-init]').forEach(btn=>{btn.onclick=()=>{let id=parseInt(btn.dataset.init);let actor=$gameActors.actor(id);if(!actor)return;actor.setup(id);toast('角色 '+actor.name()+' 已初始化','success');renderTeammates();};});}renderTeammates();}}document.querySelectorAll('.cheat-tab').forEach(tab=>{tab.addEventListener('click',()=>{document.querySelectorAll('.cheat-tab').forEach(t=>t.classList.remove('active'));tab.classList.add('active');renderContent(tab.dataset.tab);});});function openMenu(){menu.classList.add('open');overlay.classList.add('show');floatBtn.style.display='none';let activeTab=Cheat_Menu.currentTab||'player';if(activeTab==='otherPlugins')activeTab='player';document.querySelectorAll('.cheat-tab').forEach(tab=>{tab.classList.toggle('active',tab.dataset.tab===activeTab);});renderContent(activeTab);}function closeMenu(){menu.classList.remove('open');overlay.classList.remove('show');floatBtn.style.display='block';}let isDragging=false,hasMoved=false,startX=0,startY=0,startLeft=0,startTop=0;floatBtn.addEventListener('mousedown',(e)=>{e.preventDefault();isDragging=true;hasMoved=false;startX=e.clientX;startY=e.clientY;var t=floatBtn.getBoundingClientRect();startLeft=t.left;startTop=t.top;floatBtn.style.transition='none'});floatBtn.addEventListener('touchstart',(e)=>{e.preventDefault();isDragging=true;hasMoved=false;var t=e.touches[0];startX=t.clientX;startY=t.clientY;var n=floatBtn.getBoundingClientRect();startLeft=n.left;startTop=n.top;floatBtn.style.transition='none'},{passive:false});document.addEventListener('mousemove',(e)=>{if(!isDragging)return;var t=e.clientX-startX,n=e.clientY-startY;(Math.abs(t)>3||Math.abs(n)>3)&&(hasMoved=true);var i=startLeft+t,o=startTop+n;i=Math.max(0,Math.min(window.innerWidth-50,i));o=Math.max(0,Math.min(window.innerHeight-50,o));floatBtn.style.left=i+'px';floatBtn.style.top=o+'px';floatBtn.style.transform='none'});document.addEventListener('touchmove',(e)=>{if(!isDragging)return;var t=e.touches[0],n=t.clientX-startX,i=t.clientY-startY;(Math.abs(n)>3||Math.abs(i)>3)&&(hasMoved=true);var o=startLeft+n,s=startTop+i;o=Math.max(0,Math.min(window.innerWidth-50,o));s=Math.max(0,Math.min(window.innerHeight-50,s));floatBtn.style.left=o+'px';floatBtn.style.top=s+'px';floatBtn.style.transform='none'},{passive:false});floatBtn.addEventListener('mouseup',(e)=>{if(!isDragging)return;isDragging=false;floatBtn.style.transition='0.2s';hasMoved||(e.stopPropagation(),menu.classList.contains('open')?closeMenu():openMenu())});floatBtn.addEventListener('touchend',(e)=>{if(!isDragging)return;isDragging=false;floatBtn.style.transition='0.2s';hasMoved||(e.stopPropagation(),menu.classList.contains('open')?closeMenu():openMenu())});overlay.addEventListener('click',closeMenu);document.getElementById('cheatCloseBtn').addEventListener('click',closeMenu);function waitForDataManager(cb){if(typeof DataManager!=='undefined')cb();else setTimeout(()=>waitForDataManager(cb),100);}waitForDataManager(()=>{installHooks();const origMaxSavefiles=DataManager.maxSavefiles;DataManager.maxSavefiles=function(){var count=typeof origMaxSavefiles==="function"?Number(origMaxSavefiles.call(this))||0:0;return Math.max(10,count);};const origSave=DataManager.saveGame;DataManager.saveGame=function(id){$gameSystem.cheatMenuState={noClip:Cheat_Menu.noClip,noEncounter:Cheat_Menu.noEncounter,infiniteGold:Cheat_Menu.infiniteGold,infiniteItems:Cheat_Menu.infiniteItems,invincible:Cheat_Menu.invincible,infiniteMp:Cheat_Menu.infiniteMp,infiniteTp:Cheat_Menu.infiniteTp,physKill:Cheat_Menu.physKill,magicKill:Cheat_Menu.magicKill,dropRateBoost:Cheat_Menu.dropRateBoost,dropRateMultiplier:Cheat_Menu.dropRateMultiplier,autoBattle:Cheat_Menu.autoBattle,moveSpeedMultiplier:Cheat_Menu.moveSpeedMultiplier,savedPositions:Cheat_Menu.savedPositions,currentTab:Cheat_Menu.currentTab,battleSpeed:Cheat_Menu.battleSpeed,expRate:Cheat_Menu.expRate,weaponExpRate:Cheat_Menu.weaponExpRate,antiCheatEnabled:Cheat_Menu.antiCheatEnabled,unlimitedPartyMembers:Cheat_Menu.unlimitedPartyMembers,unlimitedBattleMembers:Cheat_Menu.unlimitedBattleMembers,hideFloatBtn:Cheat_Menu.hideFloatBtn};return origSave.call(this,id);};const origLoad=DataManager.loadGame;DataManager.loadGame=function(id){const result=origLoad.call(this,id);if($gameSystem.cheatMenuState){Object.assign(Cheat_Menu,$gameSystem.cheatMenuState);if(Cheat_Menu.savedPositions&&Cheat_Menu.savedPositions.length<10){let newArr=[];for(let i=0;i<10;i++)newArr.push(Cheat_Menu.savedPositions[i]||{mapId:-1,x:-1,y:-1});Cheat_Menu.savedPositions=newArr;}if(Cheat_Menu.antiCheatEnabled)installAntiCheat();if(Cheat_Menu.weaponExpRate!==undefined)applyWeaponExpRate(Cheat_Menu.weaponExpRate);if(Cheat_Menu.hideFloatBtn)floatBtn.style.opacity='0';else floatBtn.style.opacity='1';}return result;};console.log('');});})();
(function () {
  'use strict';

  var slotCount = 10;
  var saveTabActive = false;
  var busy = false;
  var slotMetadata = {};
  var pendingLoad = null;

  function showMessage(message, kind) {
    var old = document.getElementById('mmSaveToast');
    if (old) old.remove();
    var box = document.createElement('div');
    box.id = 'mmSaveToast';
    box.textContent = message;
    box.style.cssText = 'position:fixed;left:50%;bottom:28px;transform:translateX(-50%);z-index:2147483650;padding:10px 18px;border-radius:7px;color:#fff;font:14px Microsoft YaHei,sans-serif;background:' + (kind === 'error' ? '#c94c56' : '#238a65') + ';box-shadow:0 4px 16px rgba(0,0,0,.45);pointer-events:none';
    document.body.appendChild(box);
    setTimeout(function () { box.remove(); }, 2400);
  }

  function addStyle() {
    if (document.getElementById('mmSaveStyle')) return;
    var style = document.createElement('style');
    style.id = 'mmSaveStyle';
    style.textContent =
      '.cheat-tabs{grid-template-columns:repeat(8,minmax(0,1fr))!important}' +
      '.mm-save-list{display:flex;flex-direction:column;gap:7px}' +
      '.mm-save-row{display:grid;grid-template-columns:62px minmax(0,1fr) 68px 68px;gap:7px;align-items:center;min-height:48px;padding:7px 9px;background:#071a31;border:1px solid #21598d;border-radius:7px}' +
      '.mm-save-slot{font-weight:700;color:#e8eef5}.mm-save-info{min-width:0;color:#9fb3c8;font-size:12px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}' +
      '.mm-save-row button{height:32px}.mm-save-row button:disabled{opacity:.45;cursor:default}' +
      '@media(max-width:560px){.mm-save-row{grid-template-columns:50px minmax(0,1fr) 54px 54px;gap:4px;padding:6px}.mm-save-info{font-size:10px}.mm-save-row button{padding:4px!important}}';
    document.head.appendChild(style);
  }

  function loadMetadata() {
    try {
      var raw = localStorage.getItem('huamei_black377_save_meta_v3');
      slotMetadata = raw ? JSON.parse(raw) : {};
      var metadataChanged = false;
      Object.keys(slotMetadata).forEach(function (slot) {
        var info = slotMetadata[slot];
        if (!info || typeof info.title !== 'string') return;
        var title = info.title.replace(/\u534e\u7f8e\u6e38\u620f\u5c0f\u5e97\u5b58\u6863/g, '本地存档');
        if (title !== info.title) { info.title = title; metadataChanged = true; }
      });
      if (metadataChanged) localStorage.setItem('huamei_black377_save_meta_v3', JSON.stringify(slotMetadata));
    } catch (error) {
      console.error(error);
      slotMetadata = {};
    }
  }

  function persistMetadata() {
    localStorage.setItem('huamei_black377_save_meta_v3', JSON.stringify(slotMetadata));
  }

  function storageKey(slot) {
    return 'huamei_black377_save_v3_slot_' + slot;
  }

  function writeStoredValue(key, value) {
    if (window.localforage && typeof localforage.setItem === 'function') {
      return localforage.setItem(key, value).then(function () { return true; }).catch(function (error) {
        console.error(error);
        localStorage.setItem(key, value);
        return true;
      });
    }
    localStorage.setItem(key, value);
    return Promise.resolve(true);
  }

  function readStoredValue(key) {
    if (window.localforage && typeof localforage.getItem === 'function') {
      return localforage.getItem(key).then(function (value) {
        return value == null ? localStorage.getItem(key) : value;
      }).catch(function (error) {
        console.error(error);
        return localStorage.getItem(key);
      });
    }
    return Promise.resolve(localStorage.getItem(key));
  }

  function savefileInfo(slot) {
    return slotMetadata[slot] || null;
  }

  function formatInfo(slot) {
    var info = savefileInfo(slot);
    if (!info) return '空槽';
    var text = info.title || ('存档 ' + slot);
    if (info.time) {
      var date = new Date(info.time);
      if (!isNaN(date.getTime())) {
        text += '  ' + (date.getMonth() + 1) + '/' + date.getDate() + ' ' +
          String(date.getHours()).padStart(2, '0') + ':' + String(date.getMinutes()).padStart(2, '0');
      }
    }
    return text;
  }

  function storeCheatState() {
    if (!window.$gameSystem || !window.Cheat_Menu) return;
    $gameSystem.cheatMenuState = {
      noClip: Cheat_Menu.noClip,
      noEncounter: Cheat_Menu.noEncounter,
      infiniteGold: Cheat_Menu.infiniteGold,
      infiniteItems: Cheat_Menu.infiniteItems,
      invincible: Cheat_Menu.invincible,
      infiniteMp: Cheat_Menu.infiniteMp,
      infiniteTp: Cheat_Menu.infiniteTp,
      physKill: Cheat_Menu.physKill,
      magicKill: Cheat_Menu.magicKill,
      dropRateBoost: Cheat_Menu.dropRateBoost,
      dropRateMultiplier: Cheat_Menu.dropRateMultiplier,
      autoBattle: Cheat_Menu.autoBattle,
      moveSpeedMultiplier: Cheat_Menu.moveSpeedMultiplier,
      savedPositions: Cheat_Menu.savedPositions,
      currentTab: 'player',
      battleSpeed: Cheat_Menu.battleSpeed,
      expRate: Cheat_Menu.expRate,
      weaponExpRate: Cheat_Menu.weaponExpRate,
      antiCheatEnabled: Cheat_Menu.antiCheatEnabled,
      unlimitedPartyMembers: Cheat_Menu.unlimitedPartyMembers,
      unlimitedBattleMembers: Cheat_Menu.unlimitedBattleMembers,
      hideFloatBtn: Cheat_Menu.hideFloatBtn
    };
  }

  function restoreCheatState() {
    if (!window.Cheat_Menu || !window.$gameSystem || !$gameSystem.cheatMenuState) return;
    Object.assign(Cheat_Menu, $gameSystem.cheatMenuState);
    Cheat_Menu.currentTab = 'player';
    var floatButton = document.getElementById('cheatFloatBtn');
    if (floatButton) floatButton.style.opacity = Cheat_Menu.hideFloatBtn ? '0' : '1';
  }

  function saveLocal(slot) {
    storeCheatState();
    var contents = DataManager.makeSaveContents();
    var json = JsonEx.stringify(contents);
    return writeStoredValue(storageKey(slot), json).then(function () {
      slotMetadata[slot] = { time: Date.now(), title: '本地存档 ' + slot };
      persistMetadata();
      return true;
    });
  }

  function setPrototype(value, constructor) {
    if (value && constructor && constructor.prototype) Object.setPrototypeOf(value, constructor.prototype);
  }

  function repairGameObjects() {
    setPrototype(window.$gameSystem, window.Game_System);
    setPrototype(window.$gameScreen, window.Game_Screen);
    setPrototype(window.$gameTimer, window.Game_Timer);
    setPrototype(window.$gameMessage, window.Game_Message);
    setPrototype(window.$gameSwitches, window.Game_Switches);
    setPrototype(window.$gameVariables, window.Game_Variables);
    setPrototype(window.$gameSelfSwitches, window.Game_SelfSwitches);
    setPrototype(window.$gameActors, window.Game_Actors);
    setPrototype(window.$gameParty, window.Game_Party);
    setPrototype(window.$gameMap, window.Game_Map);
    setPrototype(window.$gamePlayer, window.Game_Player);
    if ($gameSystem && !$gameSystem._framesOnSave) $gameSystem._framesOnSave = 0;
    if ($gameSystem && !$gameSystem._framesOnLoad) $gameSystem._framesOnLoad = 0;
    if (typeof Ldd !== 'undefined' && !Ldd.time) Ldd.time = { shi: 0, fen: 0, miao: 0, day: 0 };
  }

  function sanitizeLoadedReferences() {
    if ($gameActors && Array.isArray($gameActors._data)) {
      for (var actorIndex = 0; actorIndex < $gameActors._data.length; actorIndex++) {
        var actor = $gameActors._data[actorIndex];
        if (!actor) continue;
        var actorId = Number(actor._actorId) || actorIndex;
        if (!window.$dataActors || !$dataActors[actorId]) {
          $gameActors._data[actorIndex] = null;
          continue;
        }
        if (!window.$dataClasses || !$dataClasses[actor._classId]) actor._classId = Number($dataActors[actorId].classId) || 1;
        if (Array.isArray(actor._skills) && window.$dataSkills) {
          actor._skills = actor._skills.filter(function (skillId) { return !!$dataSkills[skillId]; });
        }
        if (Array.isArray(actor._states) && window.$dataStates) {
          actor._states = actor._states.filter(function (stateId) { return !!$dataStates[stateId]; });
        }
        if (Array.isArray(actor._equips)) {
          for (var equipIndex = 0; equipIndex < actor._equips.length; equipIndex++) {
            var equip = actor._equips[equipIndex];
            if (!equip) continue;
            setPrototype(equip, window.Game_Item);
            var equippedObject = null;
            try { equippedObject = typeof equip.object === 'function' ? equip.object() : null; } catch (error) { console.warn(error); }
            if (Number(equip._itemId) > 0 && !equippedObject && window.Game_Item) actor._equips[equipIndex] = new Game_Item();
          }
        }
      }
    }
    if ($gameParty && Array.isArray($gameParty._actors) && window.$dataActors) {
      $gameParty._actors = $gameParty._actors.filter(function (actorId) { return !!$dataActors[actorId]; });
    }
    function cleanInventory(container, database) {
      if (!container || !database) return;
      Object.keys(container).forEach(function (id) {
        if (!database[Number(id)] || Number(container[id]) <= 0) delete container[id];
      });
    }
    cleanInventory($gameParty && $gameParty._items, window.$dataItems);
    cleanInventory($gameParty && $gameParty._weapons, window.$dataWeapons);
    cleanInventory($gameParty && $gameParty._armors, window.$dataArmors);
  }

  function applySaveContents(contents) {
    if (!contents || typeof contents !== 'object') throw new Error('存档内容为空');
    window.$gameTemp = window.Game_Temp ? new Game_Temp() : window.$gameTemp;
    window.$gameSystem = contents.system || (window.Game_System ? new Game_System() : {});
    window.$gameScreen = contents.screen || (window.Game_Screen ? new Game_Screen() : {});
    window.$gameTimer = contents.timer || (window.Game_Timer ? new Game_Timer() : {});
    window.$gameMessage = contents.message || (window.Game_Message ? new Game_Message() : {});
    window.$gameSwitches = contents.switches || (window.Game_Switches ? new Game_Switches() : {});
    window.$gameVariables = contents.variables || (window.Game_Variables ? new Game_Variables() : {});
    window.$gameSelfSwitches = contents.selfSwitches || (window.Game_SelfSwitches ? new Game_SelfSwitches() : {});
    window.$gameActors = contents.actors || (window.Game_Actors ? new Game_Actors() : {});
    window.$gameParty = contents.party || (window.Game_Party ? new Game_Party() : {});
    window.$gameTroop = window.Game_Troop ? new Game_Troop() : window.$gameTroop;
    window.$gameMap = contents.map || (window.Game_Map ? new Game_Map() : {});
    window.$gamePlayer = contents.player || (window.Game_Player ? new Game_Player() : {});
    repairGameObjects();
    sanitizeLoadedReferences();

    if (!Array.isArray($gameActors._data)) $gameActors._data = [];
    $gameActors._data.forEach(function (actor) {
      if (!actor) return;
      setPrototype(actor, window.Game_Actor);
      if (!Array.isArray(actor._equips)) actor._equips = [];
      actor._equips.forEach(function (equip) { setPrototype(equip, window.Game_Item); });
      if (!Array.isArray(actor._skills)) actor._skills = [];
      if (!Array.isArray(actor._states)) actor._states = [];
      if (!Array.isArray(actor._buffs)) actor._buffs = [];
      if (!Array.isArray(actor._buffTurns)) actor._buffTurns = [];
    });
    if (!Array.isArray($gameParty._actors)) $gameParty._actors = [];
    if (!$gameParty._items) $gameParty._items = {};
    if (!$gameParty._weapons) $gameParty._weapons = {};
    if (!$gameParty._armors) $gameParty._armors = {};
    if (!Array.isArray($gameMap._events)) $gameMap._events = [];
    if (!Array.isArray($gameMap._commonEvents)) $gameMap._commonEvents = [];
    if (!Array.isArray($gameMap._vehicles)) $gameMap._vehicles = [];
    if ($gamePlayer._followers) {
      setPrototype($gamePlayer._followers, window.Game_Followers);
      if (!Array.isArray($gamePlayer._followers._data)) $gamePlayer._followers._data = [];
      $gamePlayer._followers._data.forEach(function (follower) { setPrototype(follower, window.Game_Follower); });
    }
    if (!Array.isArray($gameSwitches._data)) $gameSwitches._data = [];
    if (!Array.isArray($gameVariables._data)) $gameVariables._data = [];
    if (!$gameSelfSwitches._data) $gameSelfSwitches._data = {};

    try {
      if (window.Game_Achievements) window.$gameAchievements = new Game_Achievements(contents.achievements || []);
      if (contents.questions) {
        window.$gameQuestions = contents.questions;
        setPrototype(window.$gameQuestions, window.Game_QuestionGroups);
      } else if (window.Game_QuestionGroups) window.$gameQuestions = new Game_QuestionGroups();
      if (window.Game_AnsweringActivity) window.$gameAnsweringActivity = new Game_AnsweringActivity();
      if ($gameActors && typeof $gameActors.checkActorsCultivate === 'function') $gameActors.checkActorsCultivate();
      if ($gameSystem && typeof $gameSystem.initLotteryData === 'function') $gameSystem.initLotteryData();
    } catch (error) {
      console.error(error);
    }
  }

  function closeMenuForLoad() {
    var menu = document.getElementById('cheatMainMenu');
    var overlay = document.getElementById('cheatOverlay');
    var floatButton = document.getElementById('cheatFloatBtn');
    if (menu) menu.classList.remove('open');
    if (overlay) overlay.classList.remove('show');
    if (floatButton) floatButton.style.display = 'block';
  }

  function mapIdFromContents(contents) {
    if (!contents || !contents.map) return 0;
    var mapId = Number(contents.map._mapId) || 0;
    if (!mapId && typeof contents.map.mapId === 'function') {
      try { mapId = Number(contents.map.mapId()) || 0; } catch (error) { console.error(error); }
    }
    return mapId;
  }

  function installLoadScene() {
    if (window.Scene_MM_SaveSlotLoad) return true;
    if (!window.Scene_Base) return false;

    function Scene_MM_SaveSlotLoad() {
      this.initialize.apply(this, arguments);
    }

    Scene_MM_SaveSlotLoad.prototype = Object.create(Scene_Base.prototype);
    Scene_MM_SaveSlotLoad.prototype.constructor = Scene_MM_SaveSlotLoad;
    Scene_MM_SaveSlotLoad.prototype.initialize = function () {
      Scene_Base.prototype.initialize.call(this);
      this._mapRequested = false;
      this._loadFinished = false;
    };
    Scene_MM_SaveSlotLoad.prototype.create = function () {
      Scene_Base.prototype.create.call(this);
      var request = pendingLoad;
      if (!request) return;
      if (request.mapId > 0) DataManager.loadMapData(request.mapId);
      this._mapRequested = true;
    };
    Scene_MM_SaveSlotLoad.prototype.isReady = function () {
      if (!Scene_Base.prototype.isReady.call(this) || !this._mapRequested) return false;
      var request = pendingLoad;
      if (!request || request.mapId <= 0) return true;
      var ready = typeof DataManager.isMapLoaded === 'function' ? DataManager.isMapLoaded() : !!window.$dataMap;
      return !!ready && !!window.$dataMap;
    };
    Scene_MM_SaveSlotLoad.prototype.start = function () {
      Scene_Base.prototype.start.call(this);
      if (this._loadFinished) return;
      this._loadFinished = true;
      var request = pendingLoad;
      if (!request) {
        SceneManager.goto(Scene_Map);
        return;
      }
      try {
        applySaveContents(request.contents);
        restoreCheatState();
        if ($gameSystem && typeof $gameSystem.onAfterLoad === 'function') {
          try {
            $gameSystem.onAfterLoad();
          } catch (afterLoadError) {
            console.warn('同能本地读档：已跳过不兼容的游戏后处理', afterLoadError);
            window.__huameiAfterLoadWarning = String(afterLoadError && afterLoadError.stack || afterLoadError);
          }
        }

        var mapId = request.mapId || ($gameMap && $gameMap.mapId ? $gameMap.mapId() : 1) || 1;
        if ($gamePlayer && mapId > 0) {
          $gamePlayer.reserveTransfer(mapId, Number($gamePlayer._x) || 0, Number($gamePlayer._y) || 0,
            Number($gamePlayer._direction) || 2, 0);
          $gamePlayer._needsMapReload = true;
        }
        pendingLoad = null;
        request.resolve(true);
        SceneManager.goto(Scene_Map);
      } catch (error) {
        console.error(error);
        pendingLoad = null;
        request.reject(error);
        SceneManager.goto(Scene_Map);
      }
    };

    window.Scene_MM_SaveSlotLoad = Scene_MM_SaveSlotLoad;
    return true;
  }

  function loadLocal(slot) {
    return readStoredValue(storageKey(slot)).then(function (json) {
      if (!json) return false;
      if (!installLoadScene()) throw new Error('本地读档场景尚未准备完成');
      var contents = JsonEx.parse(json);
      var mapId = mapIdFromContents(contents);
      if (SceneManager._scene && SceneManager._scene._messageWindow) {
        try { SceneManager._scene._messageWindow.close(); } catch (error) { console.error(error); }
      }
      closeMenuForLoad();
      return new Promise(function (resolve, reject) {
        pendingLoad = { contents: contents, mapId: mapId, resolve: resolve, reject: reject };
        SceneManager.goto(window.Scene_MM_SaveSlotLoad);
      });
    });
  }

  function setBusy(value) {
    busy = value;
    document.querySelectorAll('#mmSavePage button').forEach(function (button) { button.disabled = value; });
  }

  function refreshLabels() {
    for (var slot = 1; slot <= slotCount; slot++) {
      var label = document.getElementById('mmSaveSlotInfo' + slot);
      if (label) label.textContent = formatInfo(slot);
    }
  }

  function saveSlot(slot) {
    if (busy) return;
    if (!window.DataManager || typeof DataManager.makeSaveContents !== 'function' || !window.JsonEx || !window.$gameSystem) {
      showMessage('请进入游戏后再保存', 'error');
      return;
    }
    setBusy(true);
    Promise.resolve().then(function () {
      return saveLocal(slot);
    }).then(function () {
      refreshLabels();
      showMessage('槽位 ' + slot + ' 保存成功');
    }).catch(function (error) {
      console.error(error);
      showMessage('槽位 ' + slot + ' 保存失败：' + String(error && error.message || error).slice(0, 90), 'error');
    }).then(function () { setBusy(false); });
  }

  function loadSlot(slot) {
    if (busy) return;
    if (!window.DataManager || !window.JsonEx) {
      showMessage('本地读取接口尚未准备完成', 'error');
      return;
    }
    if (!savefileInfo(slot)) {
      showMessage('该槽位没有存档', 'error');
      return;
    }
    if (!window.confirm('读取槽位 ' + slot + '？当前未保存进度会丢失。')) return;
    setBusy(true);
    Promise.resolve().then(function () {
      return loadLocal(slot);
    }).then(function (loaded) {
      if (!loaded) throw new Error('本地存档数据不存在');
      showMessage('槽位 ' + slot + ' 读取成功');
    }).catch(function (error) {
      console.error(error);
      showMessage('槽位 ' + slot + ' 读取失败：' + String(error && error.message || error).slice(0, 90), 'error');
    }).then(function () { setBusy(false); });
  }

  function renderSavePage() {
    var content = document.getElementById('cheatContent');
    if (!content) return;
    content.innerHTML = '<div class="cheat-section" id="mmSavePage"><div class="cheat-section-title">存档（10 个独立槽位）</div>' +
      '<div class="mm-save-list">' + Array.from({ length: slotCount }, function (_, index) {
        var slot = index + 1;
        return '<div class="mm-save-row"><span class="mm-save-slot">槽位 ' + slot + '</span>' +
          '<span class="mm-save-info" id="mmSaveSlotInfo' + slot + '">' + formatInfo(slot) + '</span>' +
          '<button class="cheat-btn primary" data-mm-save="' + slot + '">保存</button>' +
          '<button class="cheat-btn" data-mm-load="' + slot + '">读取</button></div>';
      }).join('') + '</div></div>';

    content.querySelectorAll('[data-mm-save]').forEach(function (button) {
      button.onclick = function () { saveSlot(Number(button.getAttribute('data-mm-save'))); };
    });
    content.querySelectorAll('[data-mm-load]').forEach(function (button) {
      button.onclick = function () { loadSlot(Number(button.getAttribute('data-mm-load'))); };
    });
  }

  function ensureSaveTab() {
    addStyle();
    var tabs = document.querySelector('.cheat-tabs');
    if (!tabs || document.querySelector('.cheat-tab[data-tab="saves"]')) return;
    var tab = document.createElement('button');
    tab.className = 'cheat-tab';
    tab.setAttribute('data-tab', 'saves');
    tab.textContent = '存档';
    var teammateTab = tabs.querySelector('[data-tab="teammates"]');
    if (teammateTab) teammateTab.insertAdjacentElement('afterend', tab);
    else tabs.appendChild(tab);
    tab.onclick = function (event) {
      event.preventDefault();
      event.stopPropagation();
      document.querySelectorAll('.cheat-tab').forEach(function (item) { item.classList.remove('active'); });
      tab.classList.add('active');
      saveTabActive = true;
      if (window.Cheat_Menu) Cheat_Menu.currentTab = 'player';
      renderSavePage();
    };
  }

  document.addEventListener('click', function (event) {
    var tab = event.target.closest && event.target.closest('.cheat-tab');
    if (tab && tab.getAttribute('data-tab') !== 'saves') saveTabActive = false;
  }, true);

  new MutationObserver(function () {
    ensureSaveTab();
    if (saveTabActive && !document.getElementById('mmSavePage')) renderSavePage();
  }).observe(document.documentElement, { childList: true, subtree: true });

  loadMetadata();
  setInterval(function () {
    ensureSaveTab();
    if (saveTabActive) refreshLabels();
  }, 500);
  ensureSaveTab();
})();

/* 独立装备需要登记实际实例；菜单数量与添加统一按实例库存处理。 */
(function () {
  'use strict';

  function isIndependentBase(item) {
    try {
      return !!(item && !item.baseItemId && window.DataManager &&
        typeof DataManager.isIndependent === 'function' && DataManager.isIndependent(item));
    } catch (error) {
      return false;
    }
  }

  function inventoryContainer(party, item) {
    if (!party || !item || !item.id) return null;
    if (window.$dataItems && $dataItems[item.id] === item) {
      party._items = party._items || {};
      return party._items;
    }
    if (window.$dataWeapons && $dataWeapons[item.id] === item) {
      party._weapons = party._weapons || {};
      return party._weapons;
    }
    if (window.$dataArmors && $dataArmors[item.id] === item) {
      party._armors = party._armors || {};
      return party._armors;
    }
    return null;
  }

  function refreshInventoryUsers(party) {
    try {
      if (window.$gameMap && typeof $gameMap.requestRefresh === 'function') $gameMap.requestRefresh();
      if (party && typeof party.members === 'function') party.members().forEach(function (actor) {
        if (actor && typeof actor.refresh === 'function') actor.refresh();
      });
    } catch (error) {
      console.warn(error);
    }
  }

  function itemDatabase(item) {
    if (!item) return null;
    if (window.DataManager && DataManager.isWeapon && DataManager.isWeapon(item)) return window.$dataWeapons;
    if (window.DataManager && DataManager.isArmor && DataManager.isArmor(item)) return window.$dataArmors;
    if (window.DataManager && DataManager.isItem && DataManager.isItem(item)) return window.$dataItems;
    return null;
  }

  function independentInstances(party, baseItem) {
    var database = itemDatabase(baseItem);
    var container = inventoryContainer(party, baseItem);
    var result = [];
    if (!database || !container) return result;
    Object.keys(container).forEach(function (id) {
      var item = database[Number(id)];
      var amount = Math.max(0, Number(container[id]) || 0);
      if (!item || amount <= 0) return;
      if (Number(item.baseItemId) === Number(baseItem.id)) {
        for (var index = 0; index < amount; index++) result.push(item);
      }
    });
    return result;
  }

  function independentCount(party, baseItem) {
    return independentInstances(party, baseItem).length;
  }

  function registerIndependentItem(baseItem) {
    var methods = ['registerNewItem', 'createIndependentItem', 'createNewIndependentItem', 'makeNewIndependentItem'];
    for (var index = 0; index < methods.length; index++) {
      var method = methods[index];
      if (!window.DataManager || typeof DataManager[method] !== 'function') continue;
      try {
        var registered = DataManager[method](baseItem);
        if (registered && registered !== baseItem && registered.id) return registered;
      } catch (error) {
        console.warn('同能独立装备登记接口失败', method, error);
      }
    }

    var database = itemDatabase(baseItem);
    if (!database) return null;
    var instance;
    try {
      instance = window.JsonEx && JsonEx.makeDeepCopy ? JsonEx.makeDeepCopy(baseItem) :
        JSON.parse(JSON.stringify(baseItem));
    } catch (error) {
      console.warn(error);
      return null;
    }
    instance.baseItemId = Number(baseItem.id);
    instance.id = database.length;
    database.push(instance);
    return instance;
  }

  function addIndependentInstances(party, baseItem, amount) {
    var container = inventoryContainer(party, baseItem);
    if (!container) return 0;
    var added = 0;
    for (var index = 0; index < amount; index++) {
      var instance = registerIndependentItem(baseItem);
      if (!instance || !instance.id) break;
      container[instance.id] = Math.max(1, Number(container[instance.id]) || 0);
      added++;
    }
    return added;
  }

  function removeIndependentInstances(party, baseItem, amount) {
    var instances = independentInstances(party, baseItem);
    var container = inventoryContainer(party, baseItem);
    var removed = 0;
    while (instances.length && removed < amount) {
      var instance = instances.pop();
      delete container[instance.id];
      try {
        if (window.DataManager && typeof DataManager.removeIndependentItem === 'function') {
          DataManager.removeIndependentItem(instance);
        }
      } catch (error) {
        console.warn(error);
      }
      removed++;
    }
    return removed;
  }

  window.__tnMenuSetItemAmount = function (party, item, amount) {
    var container = inventoryContainer(party, item);
    if (!container) return 0;
    var target = Math.max(0, Math.floor(Number(amount) || 0));
    if (isIndependentBase(item)) {
      var current = independentCount(party, item);
      if (target > current) addIndependentInstances(party, item, target - current);
      if (target < current) removeIndependentInstances(party, item, current - target);
      refreshInventoryUsers(party);
      return independentCount(party, item);
    }
    if (target > 0) container[item.id] = target;
    else delete container[item.id];
    refreshInventoryUsers(party);
    return target;
  };

  window.__tnMenuInstallLimitedItemShield = function () {
    var registryName = '_tnMenuProtectedInventory';

    function registry() {
      if (!window.$gameSystem) return null;
      var value = $gameSystem[registryName];
      if (!value || typeof value !== 'object' || Array.isArray(value)) {
        $gameSystem[registryName] = {};
      }
      return $gameSystem[registryName];
    }

    function limitedKey(item) {
      var api = window.AH_DRS;
      if (!api || !item || typeof api.isLimitedShopItem !== 'function' ||
          !api.isLimitedShopItem(item) || typeof api.shopKeyForItem !== 'function') return '';
      return String(api.shopKeyForItem(item) || '');
    }

    function protectedAmount(item) {
      var map = registry();
      var key = limitedKey(item);
      return map && key ? Math.max(0, Math.floor(Number(map[key]) || 0)) : 0;
    }

    function installShield() {
      var api = window.AH_DRS;
      if (!api || typeof api.checkLimitedItems !== 'function' ||
          typeof api.ownedCount !== 'function') return false;
      if (api.checkLimitedItems.__tnMenuLimitedShield) return true;
      var originalCheck = api.checkLimitedItems;
      var originalOwned = api.ownedCount;
      var wrappedCheck = function () {
        var ownedAtEntry = api.ownedCount;
        api.ownedCount = function (item) {
          var actual = Math.max(0, Math.floor(Number(originalOwned.call(this, item)) || 0));
          return Math.max(0, actual - protectedAmount(item));
        };
        try {
          return originalCheck.apply(this, arguments);
        } finally {
          api.ownedCount = ownedAtEntry;
        }
      };
      wrappedCheck.__tnMenuLimitedShield = true;
      wrappedCheck.__tnMenuOriginal = originalCheck;
      api.checkLimitedItems = wrappedCheck;
      return true;
    }

    function installMenuTracking() {
      var original = window.__tnMenuSetItemAmount;
      if (typeof original !== 'function') return false;
      if (original.__tnMenuLimitedTracking) return true;
      var wrapped = function (party, item, amount) {
        var key = limitedKey(item);
        var map = registry();
        var before = party && item ? Math.max(0, Math.floor(Number(party.numItems(item)) || 0)) : 0;
        var protectedBefore = map && key ? Math.max(0, Math.floor(Number(map[key]) || 0)) : 0;
        var unprotectedBefore = Math.max(0, before - protectedBefore);
        var result = original.apply(this, arguments);
        if (map && key && party && item) {
          var after = Math.max(0, Math.floor(Number(party.numItems(item)) || 0));
          var nextProtected = Math.max(0, after - unprotectedBefore);
          if (nextProtected > 0) map[key] = nextProtected;
          else delete map[key];
        }
        return result;
      };
      wrapped.__tnMenuLimitedTracking = true;
      wrapped.__tnMenuOriginal = original;
      window.__tnMenuSetItemAmount = wrapped;
      return true;
    }

    installShield();
    installMenuTracking();
    var attempts = 0;
    var timer = setInterval(function () {
      attempts++;
      if ((installShield() && installMenuTracking()) || attempts >= 300) clearInterval(timer);
    }, 100);
    return true;
  };
  window.__tnMenuInstallLimitedItemShield();

  function installInventoryFallback() {
    if (!window.Game_Party || !Game_Party.prototype || typeof Game_Party.prototype.gainItem !== 'function') return false;
    if (Game_Party.prototype.gainItem.__huameiInventoryFallback) return true;
    var originalGainItem = Game_Party.prototype.gainItem;
    var originalNumItems = Game_Party.prototype.numItems;
    var wrappedNumItems = function (item) {
      if (isIndependentBase(item)) return independentCount(this, item);
      return originalNumItems.call(this, item);
    };
    wrappedNumItems.__huameiIndependentCount = true;
    wrappedNumItems.__huameiOriginal = originalNumItems;
    Game_Party.prototype.numItems = wrappedNumItems;
    var wrappedGainItem = function (item, amount, includeEquip) {
      var container = inventoryContainer(this, item);
      var numericAmount = Number(amount) || 0;
      var independent = isIndependentBase(item);
      var before = independent ? independentCount(this, item) : (container ? Number(container[item.id] || 0) : 0);
      var result;
      try {
        result = originalGainItem.call(this, item, amount, includeEquip);
      } catch (error) {
        if (!container || numericAmount <= 0) throw error;
        console.warn('同能库存兜底接管添加', error);
      }
      if (container && independent) {
        var expectedIndependent = Math.max(0, before + numericAmount);
        var afterIndependent = independentCount(this, item);
        if (afterIndependent < expectedIndependent) {
          addIndependentInstances(this, item, expectedIndependent - afterIndependent);
        } else if (afterIndependent > expectedIndependent) {
          removeIndependentInstances(this, item, afterIndependent - expectedIndependent);
        }
        refreshInventoryUsers(this);
      } else if (container && numericAmount > 0) {
        var after = Number(container[item.id] || 0);
        var expected = Math.max(0, before + numericAmount);
        if (after < expected) container[item.id] = expected;
        refreshInventoryUsers(this);
      }
      return result;
    };
    wrappedGainItem.__huameiInventoryFallback = true;
    wrappedGainItem.__huameiOriginal = originalGainItem;
    Game_Party.prototype.gainItem = wrappedGainItem;
    return true;
  }

  installInventoryFallback();
  setInterval(installInventoryFallback, 500);
})();

(function () {
  'use strict';

  if (window.MM_BattleMenuFix && window.MM_BattleMenuFix.version >= 3) return;

  var state = {
    activeAction: null,
    hooks: {},
    enemyHp: typeof WeakMap !== 'undefined' ? new WeakMap() : null,
    instantWin: null
  };

  function notify(message, error) {
    var old = document.getElementById('mmBattleFixToast');
    if (old) old.remove();
    var box = document.createElement('div');
    box.id = 'mmBattleFixToast';
    box.textContent = message;
    box.style.cssText = 'position:fixed;left:50%;bottom:26px;transform:translateX(-50%);z-index:2147483650;padding:9px 15px;border-radius:6px;color:#fff;font:13px Microsoft YaHei,sans-serif;background:' +
      (error ? '#c94c56' : '#238a65') + ';box-shadow:0 4px 16px rgba(0,0,0,.45);pointer-events:none';
    document.body.appendChild(box);
    setTimeout(function () { box.remove(); }, 2600);
  }

  function isEnemy(target) {
    if (!target) return false;
    if (typeof target.isEnemy === 'function') return !!target.isEnemy();
    return typeof Game_Enemy !== 'undefined' && target instanceof Game_Enemy;
  }

  function isActor(target) {
    if (!target) return false;
    if (typeof target.isActor === 'function') return !!target.isActor();
    return typeof Game_Actor !== 'undefined' && target instanceof Game_Actor;
  }

  function currentAction() {
    if (state.activeAction) return state.activeAction;
    if (window.BattleManager && BattleManager._action) return BattleManager._action;
    return null;
  }

  function killMode(action, target) {
    if (!window.Cheat_Menu || !action || !isEnemy(target)) return false;
    var subject = null;
    try { subject = action.subject && action.subject(); } catch (error) { console.error(error); }
    if (subject && typeof subject.isActor === 'function' && !subject.isActor()) return false;

    var item = null;
    try { item = action.item && action.item(); } catch (error) { console.error(error); }
    var physical = false;
    var magical = false;
    try { physical = !!(action.isPhysical && action.isPhysical()); } catch (error) { console.error(error); }
    try { magical = !!(action.isMagical && action.isMagical()); } catch (error) { console.error(error); }
    if (item) {
      physical = physical || Number(item.hitType) === 1;
      magical = magical || Number(item.hitType) === 2;
    }
    return (physical && !!Cheat_Menu.physKill) || (magical && !!Cheat_Menu.magicKill);
  }

  function lethalDamage(target, originalValue) {
    var hp = Number(target && (target.hp != null ? target.hp : target._hp)) || 0;
    var maxHp = Number(target && target.mhp) || hp;
    return Math.max(Math.abs(Number(originalValue) || 0), hp + maxHp + 1, 999999999);
  }

  function forceEnemyDead(target) {
    if (!isEnemy(target)) return;
    try {
      if (typeof target.setHp === 'function') target.setHp(0);
    } catch (error) { console.error(error); }
    target._hp = 0;
    try {
      var deathId = typeof target.deathStateId === 'function' ? target.deathStateId() : 1;
      if (typeof target.addState === 'function' &&
          !(target.isStateAffected && target.isStateAffected(deathId))) target.addState(deathId);
    } catch (error) { console.error(error); }
  }

  function hookMethod(owner, name, key, around) {
    if (!owner || typeof owner[name] !== 'function') return false;
    var existing = state.hooks[key];
    if (existing && owner[name] === existing.wrapper) return true;

    var original = owner[name];
    var wrapper = function () {
      return around.call(this, original, arguments);
    };
    wrapper._mmBattleFix = key;
    state.hooks[key] = { owner: owner, name: name, original: original, wrapper: wrapper };
    owner[name] = wrapper;
    return true;
  }

  function withAction(action, callback) {
    var previous = state.activeAction;
    state.activeAction = action || previous;
    try { return callback(); } finally { state.activeAction = previous; }
  }

  function installActionHooks() {
    if (!window.Game_Action || !Game_Action.prototype) return false;
    var proto = Game_Action.prototype;

    ['makeDamageValue', 'makeDamageValueResult'].forEach(function (name) {
      hookMethod(proto, name, 'action.' + name, function (original, args) {
        var action = this;
        return withAction(action, function () {
          var value = original.apply(action, args);
          return killMode(action, args[0]) ? lethalDamage(args[0], value) : value;
        });
      });
    });

    hookMethod(proto, 'executeDamage', 'action.executeDamage', function (original, args) {
      var action = this;
      return withAction(action, function () {
        if (killMode(action, args[0])) args[1] = lethalDamage(args[0], args[1]);
        var result = original.apply(action, args);
        if (killMode(action, args[0])) forceEnemyDead(args[0]);
        return result;
      });
    });

    hookMethod(proto, 'executeHpDamage', 'action.executeHpDamage', function (original, args) {
      var action = this;
      return withAction(action, function () {
        if (killMode(action, args[0])) args[1] = lethalDamage(args[0], args[1]);
        var result = original.apply(action, args);
        if (killMode(action, args[0])) forceEnemyDead(args[0]);
        return result;
      });
    });

    hookMethod(proto, 'apply', 'action.apply', function (original, args) {
      var action = this;
      return withAction(action, function () {
        var result = original.apply(action, args);
        if (killMode(action, args[0])) forceEnemyDead(args[0]);
        return result;
      });
    });
    return true;
  }

  function restoreActor(actor) {
    if (!actor || !window.Cheat_Menu || !Cheat_Menu.invincible) return;
    var maxHp = Number(actor.mhp) || 1;
    if (Number(actor._hp) !== maxHp) actor._hp = maxHp;
    try {
      var deathId = typeof actor.deathStateId === 'function' ? actor.deathStateId() : 1;
      if (actor.isStateAffected && actor.isStateAffected(deathId) && actor.removeState) actor.removeState(deathId);
    } catch (error) { console.error(error); }
    if (actor._istk) {
      var maxArmor = Number(actor.maxarmor);
      if (isFinite(maxArmor) && maxArmor > 0 && Number(actor._armor) !== maxArmor) actor._armor = maxArmor;
    }
  }

  function installBattlerHooks() {
    var owners = [];
    if (window.Game_BattlerBase && Game_BattlerBase.prototype) owners.push({ proto: Game_BattlerBase.prototype, key: 'base' });
    if (window.Game_Battler && Game_Battler.prototype) owners.push({ proto: Game_Battler.prototype, key: 'battler' });

    owners.forEach(function (entry) {
      hookMethod(entry.proto, 'setHp', entry.key + '.setHp', function (original, args) {
        var value = Number(args[0]);
        if (isActor(this) && window.Cheat_Menu && Cheat_Menu.invincible) value = Number(this.mhp) || 1;
        if (isEnemy(this) && value < Number(this._hp) && killMode(currentAction(), this)) value = 0;
        args[0] = value;
        var result = original.apply(this, args);
        if (isActor(this)) restoreActor(this);
        return result;
      });

      hookMethod(entry.proto, 'die', entry.key + '.die', function (original, args) {
        if (isActor(this) && window.Cheat_Menu && Cheat_Menu.invincible) {
          restoreActor(this);
          return;
        }
        return original.apply(this, args);
      });
    });

    if (window.Game_Battler && Game_Battler.prototype) {
      hookMethod(Game_Battler.prototype, 'gainHp', 'battler.gainHp', function (original, args) {
        var value = Number(args[0]) || 0;
        if (isActor(this) && window.Cheat_Menu && Cheat_Menu.invincible && value < 0) value = 0;
        if (isEnemy(this) && value < 0 && killMode(currentAction(), this)) value = -lethalDamage(this, value);
        args[0] = value;
        var result = original.apply(this, args);
        if (isActor(this)) restoreActor(this);
        if (isEnemy(this) && killMode(currentAction(), this)) forceEnemyDead(this);
        return result;
      });
    }
    return owners.length > 0;
  }

  function installBattleManagerHooks() {
    if (!window.BattleManager) return false;
    ['invokeAction', 'invokeNormalAction', 'invokeMagicReflection', 'startAction'].forEach(function (name) {
      hookMethod(BattleManager, name, 'manager.' + name, function (original, args) {
        var manager = this;
        return withAction(manager._action || currentAction(), function () {
          return original.apply(manager, args);
        });
      });
    });
    return true;
  }

  function collectBattleActors() {
    var result = [];
    function add(actor) {
      if (actor && result.indexOf(actor) < 0) result.push(actor);
    }
    try {
      if (window.$gameParty && $gameParty.allMembers) $gameParty.allMembers().forEach(add);
      if (window.$gameVariables && window.$gameActors) {
        for (var i = 1; i <= 5; i++) {
          var actorId = Number($gameVariables.value(i)) || 0;
          if (actorId > 0) add($gameActors.actor(actorId));
        }
      }
    } catch (error) { console.error(error); }
    return result;
  }

  function maintainBattleState() {
    if (!window.Cheat_Menu || !Cheat_Menu.invincible) return;
    var battle = false;
    try {
      battle = !!(window.$gameParty && $gameParty.inBattle && $gameParty.inBattle());
      if (!battle && window.Scene_Battle && window.SceneManager) battle = SceneManager._scene instanceof Scene_Battle;
    } catch (error) { console.error(error); }
    if (!battle) return;
    collectBattleActors().forEach(restoreActor);
  }

  function watchEnemyDamage() {
    if (!state.enemyHp || !window.$gameTroop || !$gameTroop.members) return;
    var action = currentAction();
    try {
      $gameTroop.members().forEach(function (enemy) {
        if (!enemy) return;
        var hp = Number(enemy._hp) || 0;
        var previous = state.enemyHp.get(enemy);
        if (previous != null && hp < previous && killMode(action, enemy)) forceEnemyDead(enemy);
        state.enemyHp.set(enemy, Number(enemy._hp) || 0);
      });
    } catch (error) { console.error(error); }
  }

  function directDrops(enemy) {
    try {
      var drops = enemy.makeDropItems && enemy.makeDropItems();
      if (Array.isArray(drops)) return drops.filter(Boolean);
    } catch (error) { console.error(error); }

    var result = [];
    try {
      var data = enemy.enemy && enemy.enemy();
      var dropRate = enemy.dropItemRate ? Number(enemy.dropItemRate()) || 1 : 1;
      (data && data.dropItems || []).forEach(function (drop) {
        if (!drop || Number(drop.kind) <= 0) return;
        if (Math.random() * Number(drop.denominator || 1) >= dropRate) return;
        var item = enemy.itemObject && enemy.itemObject(Number(drop.kind), Number(drop.dataId));
        if (item) result.push(item);
      });
    } catch (error) { console.error(error); }
    return result;
  }

  function collectRewards() {
    var rewards = { exp: 0, gold: 0, items: [] };
    var members = window.$gameTroop && $gameTroop.members ? $gameTroop.members() : [];
    members.forEach(function (enemy) {
      if (!enemy) return;
      var data = null;
      try { data = enemy.enemy && enemy.enemy(); } catch (error) { console.error(error); }
      try { rewards.exp += Math.max(0, Number(enemy.exp ? enemy.exp() : data && data.exp) || 0); } catch (error) { console.error(error); }
      try { rewards.gold += Math.max(0, Number(enemy.gold ? enemy.gold() : data && data.gold) || 0); } catch (error) { console.error(error); }
      rewards.items = rewards.items.concat(directDrops(enemy));
    });
    rewards.exp = Math.floor(rewards.exp);
    rewards.gold = Math.floor(rewards.gold);
    return rewards;
  }

  function grantRewards(rewards) {
    BattleManager._rewards = rewards;
    var expGranted = false;
    var goldGranted = false;
    var itemsGranted = false;

    try {
      if (typeof BattleManager.gainExp === 'function') {
        BattleManager.gainExp();
        expGranted = true;
      }
    } catch (error) { console.error(error); }
    try {
      if (typeof BattleManager.gainGold === 'function') {
        BattleManager.gainGold();
        goldGranted = true;
      }
    } catch (error) { console.error(error); }
    try {
      if (typeof BattleManager.gainDropItems === 'function') {
        BattleManager.gainDropItems();
        itemsGranted = true;
      }
    } catch (error) { console.error(error); }

    if (!expGranted && rewards.exp > 0 && window.$gameParty) {
      if (typeof $gameParty.gainExp === 'function') $gameParty.gainExp(rewards.exp, true);
      else if ($gameParty.allMembers) $gameParty.allMembers().forEach(function (actor) {
        if (actor && actor.gainExp) actor.gainExp(rewards.exp);
      });
    }
    if (!goldGranted && rewards.gold > 0 && window.$gameParty && $gameParty.gainGold) $gameParty.gainGold(rewards.gold);
    if (!itemsGranted && window.$gameParty && $gameParty.gainItem) rewards.items.forEach(function (item) {
      if (item) window.__tnMenuSetItemAmount($gameParty, item, $gameParty.numItems(item) + 1);
    });
  }

  function closeMenu() {
    var menu = document.getElementById('cheatMainMenu');
    var overlay = document.getElementById('cheatOverlay');
    var floatButton = document.getElementById('cheatFloatBtn');
    if (menu) menu.classList.remove('open');
    if (overlay) overlay.classList.remove('show');
    if (floatButton) floatButton.style.display = 'block';
  }

  function createInstantWin() {
    return function () {
      var inBattle = false;
      try {
        inBattle = !!(window.BattleManager && window.$gameTroop &&
          (!window.Scene_Battle || SceneManager._scene instanceof Scene_Battle));
      } catch (error) { console.error(error); }
      if (!inBattle) {
        notify('仅能在战斗中使用一键胜利', true);
        return;
      }
      if (BattleManager._mmInstantWinBusy) return;
      BattleManager._mmInstantWinBusy = true;

      try {
        var rewards = collectRewards();
        closeMenu();
        $gameTroop.members().forEach(function (enemy) {
          if (!enemy) return;
          forceEnemyDead(enemy);
          try { if (enemy.performCollapse) enemy.performCollapse(); } catch (error) { console.error(error); }
        });

        BattleManager._rewards = rewards;
        if ($gameParty.removeBattleStates) $gameParty.removeBattleStates();
        if ($gameParty.performVictory) $gameParty.performVictory();
        if (BattleManager.playVictoryMe) BattleManager.playVictoryMe();
        if (BattleManager.replayBgmAndBgs) BattleManager.replayBgmAndBgs();
        if (BattleManager.displayVictoryMessage) BattleManager.displayVictoryMessage();
        if (BattleManager.displayRewards) BattleManager.displayRewards();
        grantRewards(rewards);
        if (BattleManager.endBattle) BattleManager.endBattle(0);

        notify('胜利结算：经验 ' + rewards.exp + '，金币 ' + rewards.gold + '，掉落 ' + rewards.items.length + ' 件');
        setTimeout(function () { BattleManager._mmInstantWinBusy = false; }, 1000);
      } catch (error) {
        console.error(error);
        BattleManager._mmInstantWinBusy = false;
        notify('一键胜利结算失败', true);
      }
    };
  }

  function installInstantWinFix() {
    if (!window.Cheat_Menu) return false;
    if (!state.instantWin) state.instantWin = createInstantWin();
    if (Cheat_Menu.instantWin !== state.instantWin) Cheat_Menu.instantWin = state.instantWin;
    return true;
  }

  function installFastTouch() {
    var menu = document.getElementById('cheatMainMenu');
    if (!menu) return false;
    if (menu._mmFastTouchV3) return true;
    menu._mmFastTouchV3 = true;

    if (!document.getElementById('mmFastTouchStyle')) {
      var style = document.createElement('style');
      style.id = 'mmFastTouchStyle';
      style.textContent = '#cheatMainMenu button,#cheatMainMenu .add-sub-tab,#cheatMainMenu .dw-op,#cheatMainMenu .switch,#cheatMainMenu .mm-mode,#cheatMainMenu .mm-filter,#cheatMainMenu label.cheat-checkbox{touch-action:manipulation;-webkit-tap-highlight-color:transparent;min-height:32px}';
      document.head.appendChild(style);
    }

    var selector = 'button,.add-sub-tab,.dw-op,.switch,.mm-mode,.mm-filter,[data-mm-action],label.cheat-checkbox';
    var active = null;
    var startX = 0;
    var startY = 0;
    var moved = false;
    var dispatching = false;
    var blockUntil = 0;
    var lastTarget = null;

    menu.addEventListener('touchstart', function (event) {
      if (!event.touches || event.touches.length !== 1) return;
      active = event.target.closest ? event.target.closest(selector) : null;
      if (!active || !menu.contains(active) || active.disabled) return;
      startX = event.touches[0].clientX;
      startY = event.touches[0].clientY;
      moved = false;
    }, { capture: true, passive: true });

    menu.addEventListener('touchmove', function (event) {
      if (!active || !event.touches || !event.touches.length) return;
      if (Math.abs(event.touches[0].clientX - startX) > 16 || Math.abs(event.touches[0].clientY - startY) > 16) moved = true;
    }, { capture: true, passive: true });

    menu.addEventListener('touchend', function (event) {
      if (!active) return;
      var target = active;
      active = null;
      if (moved || target.disabled) return;
      event.preventDefault();
      event.stopPropagation();
      event.stopImmediatePropagation();
      lastTarget = target;
      blockUntil = Date.now() + 700;
      dispatching = true;
      target.click();
      dispatching = false;
    }, { capture: true, passive: false });

    menu.addEventListener('click', function (event) {
      if (dispatching || Date.now() > blockUntil || !lastTarget) return;
      if (event.target === lastTarget || lastTarget.contains(event.target)) {
        event.preventDefault();
        event.stopPropagation();
        event.stopImmediatePropagation();
      }
    }, true);
    return true;
  }

  function install() {
    installActionHooks();
    installBattlerHooks();
    installBattleManagerHooks();
    installInstantWinFix();
    installFastTouch();
  }

  window.MM_BattleMenuFix = {
    version: 3,
    killMode: killMode,
    lethalDamage: lethalDamage,
    collectRewards: collectRewards,
    grantRewards: grantRewards,
    forceEnemyDead: forceEnemyDead,
    reinstall: install
  };

  install();
  setInterval(function () {
    install();
    maintainBattleState();
    watchEnemyDamage();
  }, 60);
})();

(function () {
  window.HuameiEnhancedCore = window.HuameiEnhancedCore || {};
  window.HuameiCheatMenu = window.HuameiCheatMenu || {};
  window.HuameiCheatMenu.mount = function () {
    return document.getElementById('cheatMainMenu');
  };
  window.HuameiCheatMenu.repair = function () {
    if (document.getElementById('cheatFloatBtn') && document.getElementById('cheatMainMenu')) return true;
    if (!window.__huameiCompatRepairPending && window.AndroidBridge && AndroidBridge.reinjectHuameiMenu) {
      window.__huameiCompatRepairPending = true;
      setTimeout(function () { window.__huameiCompatRepairPending = false; }, 1600);
      AndroidBridge.reinjectHuameiMenu();
    }
    return false;
  };
  window.__huameiMenuStyleText = window.__huameiMenuStyleText || 'inverse-menu-compatible';
  if (!document.getElementById('huamei-cheat-menu-style')) {
    var marker = document.createElement('style');
    marker.id = 'huamei-cheat-menu-style';
    marker.textContent = '';
    document.head.appendChild(marker);
  }
})();

(function () {
  'use strict';

  function actorIdFromRow(row) {
    var button = row.querySelector('[data-join],[data-leave],[data-init]');
    if (!button) return 0;
    return Number(button.getAttribute('data-join') || button.getAttribute('data-leave') ||
      button.getAttribute('data-init')) || 0;
  }

  function repairMenuLabels() {
    var floatButton = document.getElementById('cheatFloatBtn');
    if (floatButton && !floatButton.querySelector('svg')) {
      // 装回 X 图标：原逻辑会强制写回 ⚡，会把图标覆盖掉
      floatButton.innerHTML = window.__mhookFloatIcon || '';
      floatButton.style.fontSize = '';
      floatButton.style.fontWeight = '';
    }

    var menu = document.getElementById('cheatMainMenu');
    if (!menu || !window.$dataActors) return;
    var actorButtons = menu.querySelectorAll('[data-join],[data-leave],[data-init]');
    var rows = [];
    for (var index = 0; index < actorButtons.length; index++) {
      var row = actorButtons[index].closest('.cheat-row');
      if (row && rows.indexOf(row) < 0) rows.push(row);
    }
    rows.forEach(function (row) {
      var actorId = actorIdFromRow(row);
      var actorData = $dataActors[actorId];
      if (!actorId || !window.__huameiVisibleActorData(actorData)) {
        row.remove();
        return;
      }
      if (!window.__huameiIsSponsorActor(actorData) || row.querySelector('.huamei-sponsor-actor')) return;
      var name = row.querySelector('span');
      if (!name) return;
      var badge = document.createElement('b');
      badge.className = 'huamei-sponsor-actor';
      badge.textContent = ' [赞助]';
      badge.style.color = '#ffd54f';
      name.appendChild(badge);
    });
  }

  new MutationObserver(repairMenuLabels).observe(document.documentElement, { childList: true, subtree: true });
  setInterval(repairMenuLabels, 500);
  repairMenuLabels();
})();
