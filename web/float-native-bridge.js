/**
 * float-native-bridge.js
 * ---------------------------------------------------------------------------
 * 「小手机」Android 壳（包名 app.floatphone.native）的网页侧封装。
 *
 * 用法：
 *   1. 把本文件放到网页站点根目录（例如 Netlify 的 public/ 下）；
 *   2. 在页面里引入：<script src="/float-native-bridge.js"></script>
 *   3. 之后用 window.FloatNativeBridge.xxx()，例如：
 *        FloatNativeBridge.saveMessage('user', '你好');
 *        const list = FloatNativeBridge.getMessages(50);
 *        const off = FloatNativeBridge.onMessage(msg => console.log('后台新消息', msg));
 *
 * 在普通浏览器里打开时，所有接口安全降级（返回空值 / false），不会报错。
 * 原生侧所有方法返回 JSON 字符串（形如 {ok:true,...}），本文件已统一解析。
 */
(function (global) {
  'use strict';

  const native = global.FloatNative;
  const available = !!(native && typeof native.ping === 'function');

  /** 后台实时消息的订阅者集合 */
  const messageListeners = new Set();

  // 原生 MainActivity 收到 Realtime 消息后会派发 floatnative:message
  // detail 为已解析的消息对象：{id, remote_id, role, content, created_at, createdAt, source}
  if (typeof global.addEventListener === 'function') {
    global.addEventListener('floatnative:message', function (event) {
      const message = event && event.detail;
      if (!message) return;
      messageListeners.forEach(function (handler) {
        try {
          handler(message);
        } catch (error) {
          console.error('[floatnative] onMessage handler error', error);
        }
      });
    });
  }

  function unavailable() {
    return { ok: false, error: 'FloatNative 不可用（当前不在小手机 App 内）' };
  }

  /** 调用原生方法并解析 JSON 返回值 */
  function invoke(name, args) {
    if (!available || typeof native[name] !== 'function') return unavailable();
    try {
      const raw = native[name].apply(native, args || []);
      if (typeof raw !== 'string') return { ok: true, data: raw };
      try {
        return JSON.parse(raw);
      } catch (parseError) {
        return { ok: false, error: '原生返回值不是合法 JSON: ' + raw };
      }
    } catch (error) {
      return { ok: false, error: (error && error.message) || String(error) };
    }
  }

  const api = {
    /** 是否运行在 App 壳内 */
    get available() {
      return available;
    },

    isAvailable: function () {
      return available;
    },

    /** 连通性自检，返回 {ok, ts, host} */
    ping: function () {
      return invoke('ping');
    },

    /** {platform, sdk, release, brand, model, appVersion, packageName, notificationsAllowed} */
    deviceInfo: function () {
      return invoke('getDeviceInfo');
    },

    // ------------------------------------------------------------- 消息

    /** 保存一条消息，返回本地自增 id；失败返回 null */
    saveMessage: function (role, content) {
      const result = invoke('saveMessage', [role, content]);
      return result.ok ? result.id : null;
    },

    /** 指定 created_at（毫秒时间戳）保存，返回本地自增 id；失败返回 null */
    saveMessageWithTime: function (role, content, createdAt) {
      const result = invoke('saveMessageWithTime', [role, content, createdAt]);
      return result.ok ? result.id : null;
    },

    /** 最近 limit 条消息（时间正序），失败返回 [] */
    getMessages: function (limit) {
      const result = invoke('getMessages', [limit || 50]);
      return result.ok ? result.data : [];
    },

    /** 增量拉取 id > lastId 的消息，失败返回 [] */
    getMessagesAfter: function (lastId, limit) {
      const result = invoke('getMessagesAfter', [lastId, limit || 50]);
      return result.ok ? result.data : [];
    },

    countMessages: function () {
      const result = invoke('countMessages');
      return result.ok ? result.count : 0;
    },

    deleteMessage: function (id) {
      return invoke('deleteMessage', [id]).ok;
    },

    clearMessages: function () {
      return invoke('clearMessages').ok;
    },

    // ------------------------------------------------------------- 设置

    setSetting: function (key, value) {
      return invoke('setSetting', [key, String(value)]).ok;
    },

    /** 不存在时返回 null */
    getSetting: function (key) {
      const result = invoke('getSetting', [key]);
      return result.ok && result.found ? result.value : null;
    },

    /** 返回普通对象（key -> value），失败返回 {} */
    getAllSettings: function () {
      const result = invoke('getAllSettings');
      return result.ok ? result.data : {};
    },

    removeSetting: function (key) {
      return invoke('removeSetting', [key]).ok;
    },

    // ------------------------------------------------------------- 通知 / 前台服务

    postNotification: function (title, body) {
      return invoke('postNotification', [title, body]).ok;
    },

    requestNotificationPermission: function () {
      return invoke('requestNotificationPermission').ok;
    },

    startRealtimeService: function () {
      return invoke('startRealtimeService').ok;
    },

    stopRealtimeService: function () {
      return invoke('stopRealtimeService').ok;
    },

    /** 改完 supabase_* 配置后重建 WebSocket（setSetting 遇到该前缀会自动调用） */
    reloadRealtimeService: function () {
      return invoke('reloadRealtimeService').ok;
    },

    /** 'connected' | 'connecting' | 'disconnected' | 'idle' | 'unknown' */
    realtimeState: function () {
      const result = invoke('getRealtimeStatus');
      return result.ok ? result.state : 'unknown';
    },

    /** 完整状态对象：{ok, state, reason?} */
    realtimeStatus: function () {
      return invoke('getRealtimeStatus');
    },

    // ------------------------------------------------------------- 保活引导

    isIgnoringBatteryOptimizations: function () {
      if (!available || typeof native.isIgnoringBatteryOptimizations !== 'function') return false;
      try {
        return !!native.isIgnoringBatteryOptimizations();
      } catch (error) {
        return false;
      }
    },

    openBatteryOptimizationSettings: function () {
      return invoke('openBatteryOptimizationSettings').ok;
    },

    openAppSettings: function () {
      return invoke('openAppSettings').ok;
    },

    // ------------------------------------------------------------- 事件

    /**
     * 订阅后台实时消息
     * @param {(message: object) => void} handler
     * @returns {() => void} 取消订阅
     */
    onMessage: function (handler) {
      if (typeof handler !== 'function') return function () {};
      messageListeners.add(handler);
      return function () {
        messageListeners.delete(handler);
      };
    }
  };

  global.FloatNativeBridge = api;

  if (typeof module === 'object' && module.exports) {
    module.exports = api;
  }
  if (typeof define === 'function' && define.amd) {
    define(function () {
      return api;
    });
  }
})(typeof window !== 'undefined' ? window : globalThis);
