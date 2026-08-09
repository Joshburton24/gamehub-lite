package com.xj.standalone.steam.wrapper.apis;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.util.Log;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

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
    private static final String FILTER_PREFS = "gamehub_lite_library_filters";
    private static final String PREF_OWNERSHIP = "ownership";
    private static final String PREF_COMPATIBILITY = "compatibility";
    private static final String PREF_CONTROLLER = "controller";
    private static final String PREF_AVAILABILITY = "availability";
    private static final String PREF_QUERY = "query";

    private static volatile Set<Integer> personalAppIds = Collections.emptySet();
    private static volatile Set<Integer> personalFilterAppIds = Collections.emptySet();
    private static volatile Set<String> personalFilterNames = Collections.emptySet();
    private static volatile Set<Integer> sharedAppIds = Collections.emptySet();
    private static volatile Set<Integer> visibleLibraryAppIds = Collections.emptySet();
    private static volatile List<Float> priceGraphValues = Collections.emptyList();
    private static volatile double personalValue;
    private static volatile double sharedValue;
    private static volatile boolean accountValuesReady;
    private static volatile boolean batchedPriceLookupRunning;
    private static volatile boolean artworkPreloadRunning;
    private static final Map<Integer, String> artworkUrls = new ConcurrentHashMap<>();
    private static final Map<Integer, String> familyCapsulePaths =
            new ConcurrentHashMap<>();
    private static final Map<Integer, Integer> controllerSupport =
            new ConcurrentHashMap<>();
    private static final List<WeakReference<TextView>> accountValueViews =
            new ArrayList<>();
    private static volatile WeakReference<Object> steamHomeView =
            new WeakReference<Object>(null);
    private static volatile WeakReference<Activity> lastMainActivity =
            new WeakReference<Activity>(null);
    private static volatile WeakReference<Context> lastUiContext =
            new WeakReference<Context>(null);
    private static volatile WeakReference<Object> priceGraphFragment =
            new WeakReference<Object>(null);
    private static volatile List<?> unfilteredSteamGames = Collections.emptyList();
    private static volatile boolean reapplyingFilter;

    private BhSteamFamilyLibrary() {}

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static List merge(List ownedGames, Object player, Long steamId) {
        if (ownedGames == null || player == null || steamId == null) {
            return ownedGames;
        }

        Set<Integer> ownedIds = collectAppIds(ownedGames);
        Set<String> initialOwnedNames = new HashSet<>();
        for (Object ownedGame : ownedGames) initialOwnedNames.add(normalizedName(ownedGame));
        personalAppIds = ownedIds;
        personalFilterAppIds = ownedIds;
        personalFilterNames = Collections.unmodifiableSet(initialOwnedNames);
        sharedAppIds = Collections.emptySet();
        visibleLibraryAppIds = ownedIds;
        priceGraphValues = Collections.emptyList();
        accountValuesReady = false;
        artworkUrls.clear();
        familyCapsulePaths.clear();
        controllerSupport.clear();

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
            Set<Integer> visiblePersonalIds = new HashSet<>();
            for (Map.Entry<Integer, Object> entry : visibleGames.entrySet()) {
                if (ownedIds.contains(entry.getKey())
                        || personalFilterNames.contains(normalizedName(entry.getValue()))) {
                    visiblePersonalIds.add(entry.getKey());
                }
            }
            personalFilterAppIds = Collections.unmodifiableSet(visiblePersonalIds);
            visibleLibraryAppIds = Collections.unmodifiableSet(
                    new HashSet<Integer>(visibleGames.keySet()));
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
        List<Float> graphPrices = new ArrayList<>();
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
                    if (price == null) {
                        if (visibleLibraryAppIds.contains(appId)) graphPrices.add(0.0f);
                        continue;
                    }

                    int initial = price.optInt("initial", -1);
                    int discounted = price.optInt("final", -1);
                    int cents = discounted >= 0 ? discounted : initial;
                    if (cents < 0) continue;
                    if (visibleLibraryAppIds.contains(appId)) {
                        graphPrices.add(cents * 0.01f);
                    }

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

            priceGraphValues = Collections.unmodifiableList(graphPrices);
            applyAccountValues(personal, personalPrices, shared, sharedPrices);
            refreshPriceGraph();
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
                if (appId != null) cacheStoreMetadata(appId, item);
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
                                cacheStoreMetadata(appId, item);
                                if (artworkUrls.containsKey(appId)) cached++;
                            }
                        } catch (Throwable error) {
                            Log.w(TAG, "Artwork batch failed safely: "
                                    + error.getClass().getSimpleName());
                        }
                    }
                    Log.i(TAG, "Background artwork ready: cached=" + cached
                            + ", requested=" + remaining.size());
                    refreshFilteredLibrary();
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

    private static void cacheStoreMetadata(int appId, JSONObject item) {
        cacheArtwork(appId, item.optJSONObject("assets"));
        JSONObject categories = item.optJSONObject("categories");
        JSONArray controllerIds = categories == null ? null
                : categories.optJSONArray("controller_categoryids");
        if (controllerIds == null || controllerIds.length() == 0) {
            controllerSupport.put(appId, 0);
            return;
        }
        int support = 1;
        for (int index = 0; index < controllerIds.length(); index++) {
            if (controllerIds.optInt(index, -1) == 28) {
                support = 2;
                break;
            }
        }
        controllerSupport.put(appId, support);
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
        dataRequest.put("include_categories", true);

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
            lastUiContext = new WeakReference<Context>(view.getContext());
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

    /** Shows separate Personal and Family quantities in Steam Personal. */
    public static String bindGameCount(TextView view, Object fallback) {
        if (view != null) {
            lastUiContext = new WeakReference<Context>(view.getContext());
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.0f);
        }
        if (personalAppIds.isEmpty() && sharedAppIds.isEmpty()) {
            return fallback == null ? "" : String.valueOf(fallback);
        }
        return String.format(Locale.US, "P %,d  |  S %,d",
                personalAppIds.size(), sharedAppIds.size());
    }

    /** Supplies GameHub's price chart with the same batched Steam prices. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static List bindPriceSource(Object fragment, List fallback) {
        if (fragment != null) priceGraphFragment = new WeakReference<Object>(fragment);
        List<Float> values = priceGraphValues;
        return values.isEmpty() ? fallback : new ArrayList(values);
    }

    /** Remembers the complete library and applies the user's lightweight filters. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static List filterSteamGames(Object homeView, List games) {
        if (games == null) return null;
        steamHomeView = new WeakReference<>(homeView);
        if (!reapplyingFilter) unfilteredSteamGames = new ArrayList<>(games);

        Context context = contextFrom(homeView);
        if (context == null) context = lastUiContext.get();
        if (context == null) context = lastMainActivity.get();
        if (context == null) return games;
        SharedPreferences prefs = context.getSharedPreferences(FILTER_PREFS, Context.MODE_PRIVATE);
        int ownership = prefs.getInt(PREF_OWNERSHIP, 0);
        int compatibility = prefs.getInt(PREF_COMPATIBILITY, 0);
        int controller = prefs.getInt(PREF_CONTROLLER, 0);
        int availability = prefs.getInt(PREF_AVAILABILITY, 0);
        String query = normalizedText(prefs.getString(PREF_QUERY, ""));
        if (ownership == 0 && compatibility == 0 && controller == 0
                && availability == 0 && query.isEmpty()) {
            return games;
        }

        List filtered = new ArrayList();
        for (Object game : games) {
            if (matchesFilters(game, ownership, compatibility, controller,
                    availability, query)) {
                filtered.add(game);
            }
        }
        Log.i(TAG, "Library filters: visible=" + filtered.size() + "/" + games.size()
                + ", ownership=" + ownership + ", compatibility=" + compatibility
                + ", controller=" + controller + ", availability=" + availability
                + ", query=" + query);
        return filtered;
    }

    private static boolean matchesFilters(Object game, int ownership, int compatibility,
            int controller, int availability, String query) {
        Object item = safeCall(game, "getItem");
        int appId = integer(safeCall(item, "getSteamAppIdInt"));
        if (appId <= 0) appId = integer(safeCall(item, "getId"));
        if (!query.isEmpty() && !normalizedText(
                string(safeCall(item, "getName"))).contains(query)) return false;
        if (ownership == 1 && !personalFilterAppIds.contains(appId)
                && !personalFilterNames.contains(normalizedText(
                        string(safeCall(item, "getName"))))) return false;
        if (ownership == 2 && !sharedAppIds.contains(appId)) return false;

        int compatibilityState = compatibilityState(game);
        if (compatibility != 0 && compatibilityState != compatibility) return false;

        int support = controllerSupport.containsKey(appId)
                ? controllerSupport.get(appId) : 0;
        if (controller == 1 && support != 2) return false;
        if (controller == 2 && support < 1) return false;
        if (controller == 3 && support != 0) return false;

        boolean ready = Boolean.TRUE.equals(safeCall(game, "isCanPlayState"));
        if (availability == 1 && !ready) return false;
        if (availability == 2 && ready) return false;
        return true;
    }

    private static int compatibilityState(Object game) {
        Object rating = safeCall(game, "getCompatibility");
        if (rating == null || Boolean.TRUE.equals(safeCall(rating, "isUnknownLevel"))
                || integer(safeCall(rating, "getLevel")) == 0) return 3;
        String description = normalizedText(string(safeCall(rating, "getTitle"))
                + " " + string(safeCall(rating, "getDesc")));
        if (description.contains("not playable") || description.contains("unplayable")
                || description.contains("unsupported") || description.contains("broken")
                || description.contains("does not run")) return 2;
        return 1;
    }

    /** Handles the RP6 library shortcuts before GameHub's original key routing. */
    public static boolean handleMainKey(Activity activity, KeyEvent event) {
        if (activity == null || event == null) return false;
        String activityName = activity.getClass().getName();
        int currentSection = mainSection(activityName);
        if (currentSection < 0) return false;
        lastMainActivity = new WeakReference<>(activity);
        lastUiContext = new WeakReference<Context>(activity);
        if (currentSection == 0) scheduleLiteNewsCleanup(activity);
        int keyCode = event.getKeyCode();
        int action = event.getAction();

        if (keyCode == KeyEvent.KEYCODE_BUTTON_Y && action == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0 && currentSection <= 1) {
            showLibraryFilters(activity);
            return true;
        }

        if ((keyCode == KeyEvent.KEYCODE_BUTTON_L1
                || keyCode == KeyEvent.KEYCODE_BUTTON_R1)
                && action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            int section = (currentSection
                    + (keyCode == KeyEvent.KEYCODE_BUTTON_L1 ? 3 : 1)) % 4;
            openMainSection(activity, section);
            String[] labels = {"Dashboard", "Game", "Download", "Settings"};
            Toast.makeText(activity, "Section: " + labels[section],
                    Toast.LENGTH_SHORT).show();
            return true;
        }

        if (keyCode != KeyEvent.KEYCODE_BUTTON_L2
                && keyCode != KeyEvent.KEYCODE_BUTTON_R2) return false;
        if (currentSection > 1) return false;

        if (action == KeyEvent.ACTION_UP) return true;
        if (event.getRepeatCount() > 0) return true;

        int direction = keyCode == KeyEvent.KEYCODE_BUTTON_L2
                ? View.FOCUS_UP : View.FOCUS_DOWN;
        dispatchDpad(activity, direction, 4);
        return true;
    }

    private static void hideLiteNews(View root) {
        if (root == null) return;
        if (root instanceof TextView) {
            String text = normalizedText(String.valueOf(((TextView) root).getText()));
            if (text.contains("gaming emulation news")) {
                ViewParent parent = root.getParent();
                if (parent instanceof View) ((View) parent).setVisibility(View.GONE);
                root.setVisibility(View.GONE);
                return;
            }
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int index = group.getChildCount() - 1; index >= 0; index--) {
                hideLiteNews(group.getChildAt(index));
            }
        }
    }

    private static void scheduleLiteNewsCleanup(final Activity activity) {
        final View decor = activity.getWindow().getDecorView();
        hideLiteNews(decor);
        decor.postDelayed(new Runnable() {
            @Override public void run() {
                hideLiteNews(decor);
            }
        }, 500L);
        decor.postDelayed(new Runnable() {
            @Override public void run() {
                hideLiteNews(decor);
            }
        }, 1500L);
    }

    private static int mainSection(String activityName) {
        if (activityName.endsWith("LandscapeLauncherMainActivity")) return 0;
        if (activityName.endsWith("GameLibraryActivity")) return 1;
        if (activityName.endsWith("DownloadManageActivity")) return 2;
        if (activityName.endsWith("SettingMainActivity")) return 3;
        return -1;
    }

    private static void openMainSection(Activity activity, int section) {
        String[] classes = {
                "com.xj.landscape.launcher.ui.main.LandscapeLauncherMainActivity",
                "com.xj.game.ui.game_library.GameLibraryActivity",
                "com.xj.winemu.ui.download.DownloadManageActivity",
                "com.xj.landscape.launcher.ui.setting.SettingMainActivity"
        };
        Intent intent = new Intent();
        intent.setClassName(activity, classes[section]);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (section == 1) intent.putExtra("gl_page_main_index", 0);
        activity.startActivity(intent);
    }

    private static boolean dispatchDpad(Activity activity, int direction, int steps) {
        final int keyCode = direction == View.FOCUS_UP
                ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
        final Activity targetActivity = activity;
        View decor = activity.getWindow().getDecorView();
        for (int index = 0; index < steps; index++) {
            decor.postDelayed(new Runnable() {
                @Override public void run() {
                    targetActivity.dispatchKeyEvent(
                            new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
                    targetActivity.dispatchKeyEvent(
                            new KeyEvent(KeyEvent.ACTION_UP, keyCode));
                }
            }, index * 90L);
        }
        return true;
    }

    private static void showLibraryFilters(final Activity activity) {
        final SharedPreferences prefs = activity.getSharedPreferences(
                FILTER_PREFS, Context.MODE_PRIVATE);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 24);
        content.setPadding(pad, dp(activity, 8), pad, 0);

        final EditText query = new EditText(activity);
        query.setHint("Search game title");
        query.setSingleLine(true);
        query.setText(prefs.getString(PREF_QUERY, ""));
        query.setTextColor(Color.WHITE);
        query.setHintTextColor(Color.LTGRAY);
        content.addView(query, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final Spinner ownership = addFilter(content, activity, "Ownership",
                new String[] {"All games", "Steam Personal", "Family Shared"},
                prefs.getInt(PREF_OWNERSHIP, 0));
        final Spinner compatibility = addFilter(content, activity, "Emulator status",
                new String[] {"All statuses", "Playable / compatible",
                        "Not playable", "Unknown"},
                prefs.getInt(PREF_COMPATIBILITY, 0));
        final Spinner controller = addFilter(content, activity, "Controller support",
                new String[] {"All games", "Full controller support",
                        "Any controller support", "Unknown / keyboard"},
                prefs.getInt(PREF_CONTROLLER, 0));
        final Spinner availability = addFilter(content, activity, "Availability",
                new String[] {"All games", "Ready to launch", "Not installed"},
                prefs.getInt(PREF_AVAILABILITY, 0));

        TextView hint = new TextView(activity);
        hint.setText("Y: Search / Filters   •   L2/R2: page up/down");
        hint.setTextColor(Color.LTGRAY);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setPadding(0, dp(activity, 18), 0, 0);
        content.addView(hint);

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("Library Filters")
                .setView(content)
                .setNegativeButton("Cancel", null)
                .setNeutralButton("Reset", null)
                .setPositiveButton("Apply", null)
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override public void onShow(DialogInterface ignored) {
                dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(
                        new View.OnClickListener() {
                            @Override public void onClick(View view) {
                                query.setText("");
                                ownership.setSelection(0);
                                compatibility.setSelection(0);
                                controller.setSelection(0);
                                availability.setSelection(0);
                            }
                        });
                dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(
                        new View.OnClickListener() {
                            @Override public void onClick(View view) {
                                prefs.edit()
                                        .putString(PREF_QUERY, query.getText().toString().trim())
                                        .putInt(PREF_OWNERSHIP, ownership.getSelectedItemPosition())
                                        .putInt(PREF_COMPATIBILITY,
                                                compatibility.getSelectedItemPosition())
                                        .putInt(PREF_CONTROLLER, controller.getSelectedItemPosition())
                                        .putInt(PREF_AVAILABILITY,
                                                availability.getSelectedItemPosition())
                                        .apply();
                                dialog.dismiss();
                                refreshFilteredLibrary();
                            }
                        });
            }
        });
        dialog.show();
    }

    private static Spinner addFilter(LinearLayout parent, Context context, String label,
            String[] options, int selection) {
        TextView title = new TextView(context);
        title.setText(label);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.setPadding(0, dp(context, 10), 0, dp(context, 3));
        parent.addView(title);
        Spinner spinner = new Spinner(context);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(context,
                android.R.layout.simple_spinner_dropdown_item, options);
        spinner.setAdapter(adapter);
        spinner.setSelection(Math.max(0, Math.min(selection, options.length - 1)));
        spinner.setFocusable(true);
        parent.addView(spinner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return spinner;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void refreshFilteredLibrary() {
        final Object home = steamHomeView.get();
        final List original = new ArrayList(unfilteredSteamGames);
        final Activity activity = lastMainActivity.get();
        if (home == null || original.isEmpty() || activity == null) return;
        activity.runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    reapplyingFilter = true;
                    call(home, "x", original);
                    call(home, "u");
                } catch (Throwable error) {
                    Log.w(TAG, "Filter refresh failed safely: "
                            + error.getClass().getSimpleName());
                } finally {
                    reapplyingFilter = false;
                }
            }
        });
    }

    private static Context contextFrom(Object value) {
        if (value instanceof View) return ((View) value).getContext();
        Object context = safeCall(value, "getContext");
        return context instanceof Context ? (Context) context : null;
    }

    private static int dp(Context context, int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                value, context.getResources().getDisplayMetrics()));
    }

    private static View findBestScrollable(View root) {
        if (root == null || root.getVisibility() != View.VISIBLE) return null;
        String className = root.getClass().getName();
        View best = className.contains("RecyclerView")
                || className.endsWith("MyContainerView")
                || root.canScrollVertically(1)
                || root.canScrollVertically(-1) ? root : null;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int index = 0; index < group.getChildCount(); index++) {
                View candidate = findBestScrollable(group.getChildAt(index));
                if (candidate != null && (best == null
                        || candidate.getWidth() * candidate.getHeight()
                        > best.getWidth() * best.getHeight())) best = candidate;
            }
        }
        return best;
    }

    private static void invokeQuietly(Object target, String name, Object... args) {
        try {
            call(target, name, args);
        } catch (Throwable error) {
            Log.w(TAG, "Navigation " + name + " failed safely");
        }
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

    private static void refreshPriceGraph() {
        final Object fragment = priceGraphFragment.get();
        final List<Float> values = priceGraphValues;
        if (fragment == null || values.isEmpty()) return;
        Object activityValue = safeCall(fragment, "getActivity");
        if (!(activityValue instanceof Activity)) return;
        ((Activity) activityValue).runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    callStatic(fragment.getClass(), "H0", fragment,
                            new ArrayList<Float>(values));
                } catch (Throwable error) {
                    Log.w(TAG, "Price graph refresh failed safely: "
                            + error.getClass().getSimpleName());
                }
            }
        });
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
        return normalizedText(string(safeCall(game, "getName")));
    }

    private static String normalizedText(String name) {
        name = name.toLowerCase(Locale.US);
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
