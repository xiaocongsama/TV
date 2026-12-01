package com.fongmi.android.tv.api.config;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Depot;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.utils.Notify;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Prefers;
import com.github.catvod.utils.Task;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 老人版远程多源自动故障转移与本地记忆管理器：
 * 1. 从公网（GitHub CDN 镜像 / Gitee）拉取最新的 elder-sources.json 并缓存到本地。
 * 2. 本地持久化记录上一次成功加载的源，下次开机直接秒连该源，不会每次都从第一个重试。
 * 3. 当当前源失效/超时时，自动顺延切换到清单中的下一个可用源，成功后更新本地记录。
 */
public class ElderSourceManager {

    private static final String KEY_ACTIVE_URL = "elder_active_vod_url";
    private static final String KEY_ACTIVE_NAME = "elder_active_vod_name";
    private static final String KEY_REMOTE_CACHE = "elder_remote_sources_cache";

    /**
     * 公网源清单地址列表（按优先级从上到下依次尝试，国内 Gitee 直连优先，GitHub CDN 兜底）。
     */
    private static final List<String> REMOTE_LIST_URLS = Arrays.asList(
            "https://gitee.com/xiaocongsama/elder_-sources/raw/master/elder-sources.json",
            "https://gitee.com/xiaocongsama/elder_-sources/raw/main/elder-sources.json",
            "https://fastly.jsdelivr.net/gh/xiaocongsama/TV@fongmi/elder-sources.json",
            "https://gcore.jsdelivr.net/gh/xiaocongsama/TV@fongmi/elder-sources.json",
            "https://gh-proxy.com/https://raw.githubusercontent.com/xiaocongsama/TV/fongmi/elder-sources.json",
            "https://raw.githubusercontent.com/xiaocongsama/TV/fongmi/elder-sources.json"
    );

    /**
     * 兜底内置源列表（仅在首次安装且公网清单完全无法访问时使用）
     */
    private static final String FALLBACK_JSON = """
            {
              "urls": [
                {"name": "饭太硬主力", "url": "http://www.饭太硬.com/tv"},
                {"name": "肥猫主力", "url": "http://肥猫.com/"},
                {"name": "OK主力", "url": "http://ok321.top/tv"},
                {"name": "饭太硬备用", "url": "http://www.饭太硬.net/tv"},
                {"name": "摸鱼儿备用", "url": "http://我不是.摸鱼儿.top"},
                {"name": "肥猫备用", "url": "http://肥猫.net/"}
              ]
            }
            """;

    public static void loadWithFailover(Callback callback) {
        // 先静默在后台拉取公网最新源清单更新本地缓存
        Task.submit(ElderSourceManager::refreshRemoteList);

        // 优先使用本地记录的上一次成功源（或 Room 中已有配置）
        Config current = resolveInitialConfig();
        Set<String> tried = new LinkedHashSet<>();
        if (!current.isEmpty()) tried.add(current.getUrl());

        loadCandidate(current, tried, false, callback);
    }

    private static Config resolveInitialConfig() {
        String activeUrl = Prefers.getString(KEY_ACTIVE_URL);
        String activeName = Prefers.getString(KEY_ACTIVE_NAME);
        if (!TextUtils.isEmpty(activeUrl)) {
            return Config.find(activeUrl, TextUtils.isEmpty(activeName) ? "家庭影院" : activeName, BaseConfig.VOD);
        }
        Config saved = Config.vod();
        if (!saved.isEmpty()) return saved;

        List<Depot> candidates = getCachedCandidates();
        if (!candidates.isEmpty()) {
            Depot first = candidates.get(0);
            return Config.find(first.getUrl(), first.getName(), BaseConfig.VOD);
        }
        return saved;
    }

    private static void loadCandidate(Config target, Set<String> tried, boolean refreshedRemote, Callback finalCallback) {
        if (target == null || target.isEmpty()) {
            tryNextCandidate(tried, refreshedRemote, finalCallback);
            return;
        }
        VodConfig.load(target, new Callback() {
            @Override
            public void success() {
                // 加载成功：本地记住当前可用源，下次直接秒连
                Prefers.put(KEY_ACTIVE_URL, target.getUrl());
                if (!TextUtils.isEmpty(target.getName())) {
                    Prefers.put(KEY_ACTIVE_NAME, target.getName());
                }
                finalCallback.success();
            }

            @Override
            public void error(String msg) {
                tryNextCandidate(tried, refreshedRemote, finalCallback);
            }
        });
    }

    private static void tryNextCandidate(Set<String> tried, boolean refreshedRemote, Callback finalCallback) {
        // 如果还没强刷过公网清单，失败时立刻去公网拉一次最新清单，确保能拿到你刚更新的源
        if (!refreshedRemote) {
            Task.submit(() -> {
                refreshRemoteList();
                App.post(() -> tryNextCandidate(tried, true, finalCallback));
            });
            return;
        }

        List<Depot> candidates = getCachedCandidates();
        for (Depot depot : candidates) {
            if (TextUtils.isEmpty(depot.getUrl()) || tried.contains(depot.getUrl())) continue;
            tried.add(depot.getUrl());
            String name = TextUtils.isEmpty(depot.getName()) ? "备用线路" : depot.getName();
            Notify.show("正在自动切换线路：" + name);
            Config next = Config.find(depot.getUrl(), name, BaseConfig.VOD);
            loadCandidate(next, tried, true, finalCallback);
            return;
        }

        finalCallback.error("所有视频源暂时不可用，请检查网络或更新远程源清单");
    }

    private static synchronized void refreshRemoteList() {
        for (String listUrl : REMOTE_LIST_URLS) {
            try {
                String body = OkHttp.string(listUrl);
                List<Depot> parsed = parseDepots(body);
                if (!parsed.isEmpty()) {
                    Prefers.put(KEY_REMOTE_CACHE, body);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static List<Depot> getCachedCandidates() {
        Map<String, Depot> ordered = new LinkedHashMap<>();
        String cached = Prefers.getString(KEY_REMOTE_CACHE);
        for (Depot d : parseDepots(cached)) {
            if (!TextUtils.isEmpty(d.getUrl())) ordered.putIfAbsent(d.getUrl(), d);
        }
        for (Depot d : parseDepots(FALLBACK_JSON)) {
            if (!TextUtils.isEmpty(d.getUrl())) ordered.putIfAbsent(d.getUrl(), d);
        }
        return new ArrayList<>(ordered.values());
    }

    private static List<Depot> parseDepots(String json) {
        if (TextUtils.isEmpty(json)) return new ArrayList<>();
        try {
            JsonObject obj = Json.parse(json).getAsJsonObject();
            if (obj != null && obj.has("urls")) {
                return Depot.arrayFrom(obj.getAsJsonArray("urls").toString());
            }
        } catch (Throwable ignored) {
        }
        return new ArrayList<>();
    }
}
