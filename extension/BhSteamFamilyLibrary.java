package com.xj.standalone.steam.wrapper.apis;

import android.util.Log;
import android.util.TypedValue;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Adds Steam Families titles to GameHub's owned-games result.
 *
 * <p>GameHub only calls Player.GetOwnedGames, which intentionally excludes
 * games borrowed through Steam Families. The JavaSteam build bundled in
 * GameHub already contains FamilyGroups.GetFamilyGroupForUser and
 * FamilyGroups.GetSharedLibraryApps. This bridge calls those APIs and maps
 * their SharedApp records into GameHub's existing OwnedGame model.</p>
 *
 * <p>The implementation is reflection-only so the extension can continue to
 * compile against android.jar, just like the other GameHub Lite extensions.
 * It fails open: any Steam/API/model mismatch returns the original owned list.</p>
 */
public final class BhSteamFamilyLibrary {
    private static final String TAG = "GHL-FamilyLibrary";
    private static final long RPC_TIMEOUT_SECONDS = 20L;

    private static final String FAMILY_SERVICE =
            "in.dragonbra.javasteam.rpc.service.FamilyGroups";
    private static final String FAMILY_FOR_USER_REQUEST =
            "in.dragonbra.javasteam.protobufs.steamclient."
                    + "SteammessagesFamilygroupsSteamclient$"
                    + "CFamilyGroups_GetFamilyGroupForUser_Request";
    private static final String SHARED_APPS_REQUEST =
            "in.dragonbra.javasteam.protobufs.steamclient."
                    + "SteammessagesFamilygroupsSteamclient$"
                    + "CFamilyGroups_GetSharedLibraryApps_Request";
    private static final String OWNED_GAME =
            "com.xj.standalone.steam.data.bean.player.OwnedGame";
    private static final String STORE_ASSET_BASE =
            "https://shared.cloudflare.steamstatic.com/store_item_assets/";

    private static volatile Set<Integer> personalAppIds = Collections.emptySet();
    private static volatile Set<Integer> sharedAppIds = Collections.emptySet();
    private static volatile double personalValue;
    private static volatile double sharedValue;
    private static volatile boolean accountValuesReady;
    private static volatile boolean batchedPriceLookupRunning;
    private static volatile boolean artworkPreloadRunning;
    private static final Map<Integer, String> artworkUrls = new ConcurrentHashMap<>();
    private static final Map<Integer, String> familyCapsulePaths =
            new ConcurrentHashMap<>();
    private static final List<WeakReference<TextView>> accountValueViews =
            new ArrayList<>();

    private BhSteamFamilyLibrary() {}

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static List merge(List ownedGames, Object player, Long steamId) {
        if (ownedGames == null || player == null || steamId == null) {
            return ownedGames;
        }

        Set<Integer> ownedIds = collectAppIds(ownedGames);
        personalAppIds = ownedIds;
        sharedAppIds = Collections.emptySet();
        accountValuesReady = false;
        artworkUrls.clear();
        familyCapsulePaths.clear();

        try {
            Object unifiedMessages = call(player, "getUnifiedMessages");
            if (unifiedMessages == null) return sortedCopy(ownedGames);

            Class<?> familyServiceClass = Class.forName(FAMILY_SERVICE);
            Object familyService = call(unifiedMessages, "createService", familyServiceClass);
            if (familyService == null) return sortedCopy(ownedGames);

            long familyGroupId = getFamilyGroupId(familyService, steamId.longValue());
            if (familyGroupId == 0L) {
                Log.i(TAG, "Steam account is not in a Family group");
                return sortedCopy(ownedGames);
            }

            List sharedApps = getSharedApps(familyService, familyGroupId, steamId.longValue());
            if (sharedApps == null || sharedApps.isEmpty()) {
                Log.i(TAG, "Steam Family returned no shareable games");
                return sortedCopy(ownedGames);
            }

            Map<Integer, Object> allGames = new LinkedHashMap<>();
            for (Object game : ownedGames) {
                Integer appId = integerValue(call(game, "getAppid"));
                if (appId != null && appId > 0) {
                    allGames.put(appId, game);
                }
            }

            int added = 0;
            Set<Integer> familyIds = new HashSet<>();
            for (Object sharedApp : sharedApps) {
                Integer appId = integerValue(call(sharedApp, "getAppid"));
                if (appId == null || appId <= 0 || allGames.containsKey(appId)) continue;

                Object mapped = toOwnedGame(sharedApp);
                if (mapped != null) {
                    allGames.put(appId, mapped);
                    familyIds.add(appId);
                    added++;
                }
            }

            Map<Integer, Object> visibleGames = deduplicateByName(allGames, familyIds);
            int replacedAliases = allGames.size() - visibleGames.size();
            familyIds.retainAll(visibleGames.keySet());
            sharedAppIds = Collections.unmodifiableSet(familyIds);

            Log.i(TAG, "Merged Steam library: owned=" + ownedGames.size()
                    + ", family=" + added + ", aliasesReplaced=" + replacedAliases
                    + ", total=" + visibleGames.size());
            List sortedGames = sortedCopy(new ArrayList(visibleGames.values()));
            preloadVisibleArtwork(sortedGames);
            startRemainingArtworkPreload(sortedGames);
            return sortedGames;
        } catch (Throwable error) {
            Log.w(TAG, "Family-library merge failed safely: "
                    + error.getClass().getSimpleName());
            sharedAppIds = Collections.emptySet();
            return sortedCopy(ownedGames);
        }
    }

    /** Records the existing GameHub price batch as separate personal/shared totals. */
    public static void recordAccountValues(Map<?, ?> prices) {
        if (prices == null || personalAppIds.isEmpty()) return;

        double personal = 0.0;
        double shared = 0.0;
        int personalPrices = 0;
        int sharedPrices = 0;
        try {
            for (Map.Entry<?, ?> entry : prices.entrySet()) {
                Integer appId = appIdValue(entry.getKey());
                Object price = entry.getValue();
                if (appId == null || price == null || integer(call(price, "a")) != 200) {
                    continue;
                }

                int discounted = integer(call(price, "f"));
                int cents = discounted >= 0 ? discounted : integer(call(price, "d"));
                if (cents < 0) continue;

                if (personalAppIds.contains(appId)) {
                    personal += cents * 0.01;
                    personalPrices++;
                }
                if (sharedAppIds.contains(appId)) {
                    shared += cents * 0.01;
                    sharedPrices++;
                }
            }

            if (personalPrices == 0 && sharedPrices == 0
                    && (!personalAppIds.isEmpty() || !sharedAppIds.isEmpty())) {
                Log.i(TAG, "Original price request was empty; retrying in Steam batches");
                startBatchedPriceLookup();
                return;
            }

            applyAccountValues(personal, personalPrices, shared, sharedPrices);
        } catch (Throwable error) {
            accountValuesReady = false;
            Log.w(TAG, "Account-value split failed safely: "
                    + error.getClass().getSimpleName());
        }
    }

    private static void applyAccountValues(double personal, int personalPrices,
            double shared, int sharedPrices) {
        personalValue = personal;
        sharedValue = shared;
        accountValuesReady = true;
        Log.i(TAG, String.format(Locale.US,
                "Account values: personal=%.2f (%d priced), shared=%.2f (%d priced)",
                personal, personalPrices, shared, sharedPrices));
        refreshAccountValueViews();
    }

    private static synchronized void startBatchedPriceLookup() {
        if (batchedPriceLookupRunning) return;
        batchedPriceLookupRunning = true;

        final Set<Integer> personalSnapshot = new HashSet<>(personalAppIds);
        final Set<Integer> sharedSnapshot = new HashSet<>(sharedAppIds);
        new Thread(new Runnable() {
            @Override
            public void run() {
                loadPricesInBatches(personalSnapshot, sharedSnapshot);
            }
        }, "GHL-SteamPriceBatches").start();
    }

    private static void loadPricesInBatches(Set<Integer> personalIds,
            Set<Integer> sharedIds) {
        List<Integer> allIds = new ArrayList<>(personalIds);
        for (Integer appId : sharedIds) {
            if (!personalIds.contains(appId)) allIds.add(appId);
        }
        Collections.sort(allIds);

        double personal = 0.0;
        double shared = 0.0;
        int personalPrices = 0;
        int sharedPrices = 0;
        final int batchSize = 200;

        try {
            for (int start = 0; start < allIds.size(); start += batchSize) {
                int end = Math.min(start + batchSize, allIds.size());
                StringBuilder ids = new StringBuilder();
                for (int index = start; index < end; index++) {
                    if (ids.length() > 0) ids.append(',');
                    ids.append(allIds.get(index));
                }

                JSONObject response = readSteamPrices(ids.toString());
                for (int index = start; index < end; index++) {
                    Integer appId = allIds.get(index);
                    JSONObject app = response.optJSONObject(String.valueOf(appId));
                    JSONObject data = app == null ? null : app.optJSONObject("data");
                    JSONObject price = data == null ? null
                            : data.optJSONObject("price_overview");
                    if (price == null) continue;

                    int initial = price.optInt("initial", -1);
                    int discounted = price.optInt("final", -1);
                    int cents = discounted >= 0 ? discounted : initial;
                    if (cents < 0) continue;

                    if (personalIds.contains(appId)) {
                        personal += cents * 0.01;
                        personalPrices++;
                    }
                    if (sharedIds.contains(appId)) {
                        shared += cents * 0.01;
                        sharedPrices++;
                    }
                }
            }

            applyAccountValues(personal, personalPrices, shared, sharedPrices);
        } catch (Throwable error) {
            accountValuesReady = false;
            Log.w(TAG, "Batched Steam price lookup failed safely: "
                    + error.getClass().getSimpleName());
        } finally {
            batchedPriceLookupRunning = false;
        }
    }

    private static void preloadVisibleArtwork(List<?> sortedGames) {
        List<Integer> firstPage = new ArrayList<>();
        for (Object game : sortedGames) {
            Integer appId = integerValue(safeCall(game, "getAppid"));
            if (appId != null && appId > 0) firstPage.add(appId);
            if (firstPage.size() >= 50) break;
        }
        if (firstPage.isEmpty()) return;

        try {
            JSONArray items = readSteamStoreItems(firstPage);
            for (int index = 0; index < items.length(); index++) {
                JSONObject item = items.optJSONObject(index);
                if (item == null) continue;
                Integer appId = integerValue(item.opt("appid"));
                if (appId != null) cacheArtwork(appId, item.optJSONObject("assets"));
            }
        } catch (Throwable error) {
            Log.w(TAG, "Visible artwork preload failed safely: "
                    + error.getClass().getSimpleName());
        }
    }

    private static synchronized void startRemainingArtworkPreload(List<?> sortedGames) {
        if (artworkPreloadRunning || sortedGames.size() <= 50) return;

        final List<Integer> remaining = new ArrayList<>();
        for (int index = 50; index < sortedGames.size(); index++) {
            Integer appId = integerValue(safeCall(sortedGames.get(index), "getAppid"));
            if (appId != null && appId > 0) remaining.add(appId);
        }
        if (remaining.isEmpty()) return;

        artworkPreloadRunning = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                int cached = 0;
                final int batchSize = 200;
                try {
                    for (int start = 0; start < remaining.size(); start += batchSize) {
                        List<Integer> batch = remaining.subList(start,
                                Math.min(start + batchSize, remaining.size()));
                        try {
                            JSONArray items = readSteamStoreItems(batch);
                            for (int index = 0; index < items.length(); index++) {
                                JSONObject item = items.optJSONObject(index);
                                if (item == null) continue;
                                Integer appId = integerValue(item.opt("appid"));
                                if (appId == null) continue;
                                cacheArtwork(appId, item.optJSONObject("assets"));
                                if (artworkUrls.containsKey(appId)) cached++;
                            }
                        } catch (Throwable error) {
                            Log.w(TAG, "Artwork batch failed safely: "
                                    + error.getClass().getSimpleName());
                        }
                    }
                    Log.i(TAG, "Background artwork ready: cached=" + cached
                            + ", requested=" + remaining.size());
                } finally {
                    artworkPreloadRunning = false;
                }
            }
        }, "GHL-SteamArtworkBatches").start();
    }

    private static void cacheArtwork(int appId, JSONObject assets) {
        if (assets == null) return;
        String format = assets.optString("asset_url_format", "");
        String header = assets.optString("header", "");
        if (format.isEmpty() || header.isEmpty()) return;
        artworkUrls.put(appId, STORE_ASSET_BASE
                + format.replace("${FILENAME}", header));
    }

    private static JSONArray readSteamStoreItems(List<Integer> appIds) throws Exception {
        JSONArray ids = new JSONArray();
        for (Integer appId : appIds) {
            JSONObject id = new JSONObject();
            id.put("appid", appId);
            ids.put(id);
        }

        JSONObject context = new JSONObject();
        context.put("language", "english");
        context.put("country_code", "US");
        context.put("steam_realm", 1);

        JSONObject dataRequest = new JSONObject();
        dataRequest.put("include_assets", true);

        JSONObject input = new JSONObject();
        input.put("ids", ids);
        input.put("context", context);
        input.put("data_request", dataRequest);

        String encoded = URLEncoder.encode(input.toString(), "UTF-8");
        URL url = new URL("https://api.steampowered.com/"
                + "IStoreBrowseService/GetItems/v1/?input_json=" + encoded);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(10000);
        connection.setRequestProperty("User-Agent", "GameHub-Lite-Family/1.0");
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("Steam Store HTTP " + status);
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), "UTF-8"));
            try {
                StringBuilder body = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) body.append(line);
                JSONObject response = new JSONObject(body.toString())
                        .optJSONObject("response");
                JSONArray items = response == null ? null
                        : response.optJSONArray("store_items");
                return items == null ? new JSONArray() : items;
            } finally {
                reader.close();
            }
        } finally {
            connection.disconnect();
        }
    }

    private static JSONObject readSteamPrices(String appIds) throws Exception {
        URL url = new URL("https://store.steampowered.com/api/appdetails/?appids="
                + appIds + "&cc=us&filters=price_overview");
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(10000);
        connection.setRequestProperty("User-Agent", "GameHub-Lite-Family/1.0");
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("Steam Store HTTP " + status);
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), "UTF-8"));
            try {
                StringBuilder body = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) body.append(line);
                return new JSONObject(body.toString());
            } finally {
                reader.close();
            }
        } finally {
            connection.disconnect();
        }
    }

    /** Resolves current hashed Steam artwork, with Family metadata as a fallback. */
    public static String artworkUrl(int appId, String capsuleFilename) {
        String resolved = artworkUrls.get(appId);
        if (resolved != null && !resolved.isEmpty()) return resolved;
        String familyCapsule = familyCapsulePaths.get(appId);
        if (familyCapsule != null && !familyCapsule.isEmpty()) {
            return STORE_ASSET_BASE + "steam/apps/" + appId + "/" + familyCapsule;
        }
        return STORE_ASSET_BASE + "steam/apps/" + appId + "/header.jpg";
    }

    /** Formats the two totals for GameHub's existing account-value TextViews. */
    public static String formatAccountValues(Object fallback) {
        if (!accountValuesReady) return fallback == null ? "" : String.valueOf(fallback);
        return String.format(Locale.US, "%,.2f  |  %,.2f",
                personalValue, sharedValue);
    }

    /** Registers a visible value field so the asynchronous price batch can refresh it. */
    public static String bindAccountValue(TextView view, Object fallback) {
        if (view != null) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.0f);
            synchronized (accountValueViews) {
                for (int index = accountValueViews.size() - 1; index >= 0; index--) {
                    TextView existing = accountValueViews.get(index).get();
                    if (existing == null) accountValueViews.remove(index);
                    else if (existing == view) return formatAccountValues(fallback);
                }
                accountValueViews.add(new WeakReference<>(view));
            }
        }
        return formatAccountValues(fallback);
    }

    private static void refreshAccountValueViews() {
        final String formatted = formatAccountValues("");
        synchronized (accountValueViews) {
            for (int index = accountValueViews.size() - 1; index >= 0; index--) {
                final TextView view = accountValueViews.get(index).get();
                if (view == null) {
                    accountValueViews.remove(index);
                    continue;
                }
                view.post(new Runnable() {
                    @Override
                    public void run() {
                        view.setText(formatted);
                    }
                });
            }
        }
    }

    private static Set<Integer> collectAppIds(List<?> games) {
        Set<Integer> ids = new HashSet<>();
        for (Object game : games) {
            try {
                Integer appId = integerValue(call(game, "getAppid"));
                if (appId != null && appId > 0) ids.add(appId);
            } catch (Throwable ignored) {
                // A malformed record should not prevent the remaining library loading.
            }
        }
        return Collections.unmodifiableSet(ids);
    }

    private static String normalizedName(Object game) {
        String name = string(safeCall(game, "getName")).toLowerCase(Locale.US);
        return name.replace("™", "").replace("®", "")
                .replaceAll("[^a-z0-9]+", " ").trim();
    }

    private static Map<Integer, Object> deduplicateByName(Map<Integer, Object> games,
            Set<Integer> familyIds) {
        Map<String, Object> byName = new LinkedHashMap<>();
        for (Map.Entry<Integer, Object> entry : games.entrySet()) {
            String name = normalizedName(entry.getValue());
            String key = name.isEmpty() ? "appid:" + entry.getKey() : name;
            Object existing = byName.get(key);
            if (existing == null) {
                byName.put(key, entry.getValue());
                continue;
            }

            Integer existingId = integerValue(safeCall(existing, "getAppid"));
            boolean existingIsFamily = existingId != null && familyIds.contains(existingId);
            if (familyIds.contains(entry.getKey()) && !existingIsFamily) {
                byName.put(key, entry.getValue());
            }
        }

        Map<Integer, Object> result = new LinkedHashMap<>();
        for (Object game : byName.values()) {
            Integer appId = integerValue(safeCall(game, "getAppid"));
            if (appId != null && appId > 0) result.put(appId, game);
        }
        return result;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static List sortedCopy(List games) {
        List sorted = new ArrayList(games);
        Collections.sort(sorted, new Comparator<Object>() {
            @Override
            public int compare(Object left, Object right) {
                String leftKey = sortKey(left);
                String rightKey = sortKey(right);
                int byName = leftKey.compareToIgnoreCase(rightKey);
                if (byName != 0) return byName;
                return integer(safeCall(left, "getAppid"))
                        - integer(safeCall(right, "getAppid"));
            }
        });
        return sorted;
    }

    private static String sortKey(Object game) {
        String sortAs = string(safeCall(game, "getSortAs")).trim();
        if (!sortAs.isEmpty()) return sortAs;
        return string(safeCall(game, "getName")).trim();
    }

    private static Object safeCall(Object target, String name) {
        try {
            return call(target, name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long getFamilyGroupId(Object familyService, long steamId) throws Exception {
        Class<?> requestClass = Class.forName(FAMILY_FOR_USER_REQUEST);
        Object builder = callStatic(requestClass, "newBuilder");
        call(builder, "setSteamid", steamId);
        call(builder, "setIncludeFamilyGroupResponse", false);
        Object request = call(builder, "build");

        Object response = await(call(familyService, "getFamilyGroupForUser", request));
        if (!isOk(response)) return 0L;

        Object body = call(response, "getBody");
        Long familyGroupId = longValue(call(body, "getFamilyGroupid"));
        return familyGroupId == null ? 0L : familyGroupId;
    }

    @SuppressWarnings("rawtypes")
    private static List getSharedApps(Object familyService, long familyGroupId, long steamId)
            throws Exception {
        Class<?> requestClass = Class.forName(SHARED_APPS_REQUEST);
        Object builder = callStatic(requestClass, "newBuilder");
        call(builder, "setFamilyGroupid", familyGroupId);
        call(builder, "setSteamid", steamId);
        call(builder, "setIncludeOwn", true);
        call(builder, "setIncludeExcluded", false);
        call(builder, "setIncludeNonGames", false);
        call(builder, "setLanguage", "english");
        Object request = call(builder, "build");

        Object response = await(call(familyService, "getSharedLibraryApps", request));
        if (!isOk(response)) return Collections.emptyList();

        Object body = call(response, "getBody");
        Object apps = call(body, "getAppsList");
        return apps instanceof List ? (List) apps : Collections.emptyList();
    }

    private static Object toOwnedGame(Object sharedApp) throws Exception {
        Class<?> ownedGameClass = Class.forName(OWNED_GAME);
        Constructor<?> constructor = null;
        for (Constructor<?> candidate : ownedGameClass.getConstructors()) {
            if (candidate.getParameterTypes().length == 19) {
                constructor = candidate;
                break;
            }
        }
        if (constructor == null) return null;

        int appId = integer(call(sharedApp, "getAppid"));
        String name = string(call(sharedApp, "getName"));
        String iconHash = string(call(sharedApp, "getImgIconHash"));
        String capsule = string(call(sharedApp, "getCapsuleFilename"));
        if (!capsule.isEmpty()) familyCapsulePaths.put(appId, capsule);
        String sortAs = string(call(sharedApp, "getSortAs"));
        if (sortAs.isEmpty()) sortAs = name;

        Object descriptors = call(sharedApp, "getContentDescriptorsList");
        List<?> contentDescriptors = descriptors instanceof List
                ? (List<?>) descriptors : Collections.emptyList();

        return constructor.newInstance(
                appId,
                name,
                0,
                0,
                iconHash,
                false,
                0,
                0,
                0,
                0,
                integer(call(sharedApp, "getRtLastPlayed")),
                capsule,
                sortAs,
                false,
                false,
                false,
                false,
                contentDescriptors,
                0
        );
    }

    private static Object await(Object asyncJob) throws Exception {
        Object future = call(asyncJob, "toFuture");
        if (!(future instanceof CompletableFuture)) return null;
        return ((CompletableFuture<?>) future).get(RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private static boolean isOk(Object response) throws Exception {
        if (response == null) return false;
        Object result = call(response, "getResult");
        return result != null && "OK".equalsIgnoreCase(String.valueOf(result));
    }

    private static Object callStatic(Class<?> type, String name, Object... args) throws Exception {
        return invoke(null, type.getMethods(), name, args);
    }

    private static Object call(Object target, String name, Object... args) throws Exception {
        if (target == null) return null;
        return invoke(target, target.getClass().getMethods(), name, args);
    }

    private static Object invoke(Object target, Method[] methods, String name, Object... args)
            throws Exception {
        for (Method method : methods) {
            if (method.getName().equals(name)
                    && method.getParameterTypes().length == args.length) {
                return method.invoke(target, args);
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static int integer(Object value) {
        Integer parsed = integerValue(value);
        return parsed == null ? 0 : parsed;
    }

    private static Integer integerValue(Object value) {
        return value instanceof Number ? ((Number) value).intValue() : null;
    }

    private static Integer appIdValue(Object value) {
        Integer number = integerValue(value);
        if (number != null) return number;
        try {
            return value == null ? null : Integer.valueOf(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Long longValue(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : null;
    }
}
