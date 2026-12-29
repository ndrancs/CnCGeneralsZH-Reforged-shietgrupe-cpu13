package io.github.olcayseygan.zerohourreforged;

import android.content.Context;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.libsdl.app.R;

/**
 * The site's signed mod catalog and verified installer, mirroring the desktop launcher's mods.js and
 * download.js. GET /api/mods answers {"mods":[...]} with X-Signature, base64 of an Ed25519 signature
 * over the exact response bytes. Every file is fetched into Mods/.download/<id>-<version>, checked at
 * the catalog's exact size and SHA-256, and only then moved into Mods/<id>; a folder the launcher did
 * not install from the catalog is never replaced or removed.
 */
final class ModCatalog {
    static final String DEFAULT_URL = "https://zerohour.gg/api/mods";
    static final String DEFAULT_PUBKEY = "uy53HbWi7Qyfe7Ot5gQ49E0C665ETkT9kfJFs0ltpuU=";

    static final String MOD_MANIFEST = "mod.json";
    static final String MOD_CATALOG_SOURCE = "catalog";
    private static final String STAGING_DIRECTORY = ".download";
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-]{0,31}$");
    private static final Pattern REPLACED_PATTERN = Pattern.compile("^([a-z0-9][a-z0-9-]{0,31})-replaced-\\d{13}$");
    private static final Pattern VERSION_PATTERN = Pattern.compile("^[^,@\\s]{1,32}$");
    private static final Pattern REQUIRES_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-]{0,31}@[^,@\\s]{1,32}$");
    private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern DEVICE_NAME = Pattern.compile("^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern BAD_PATH_CHARS = Pattern.compile("[:\\\\*?\"<>|]");
    private static final Pattern TEMPLATE = Pattern.compile("\\{(\\w+)\\}");
    private static final long[] MOVE_RETRY_DELAYS = { 250, 500, 1000, 2000, 4000, 8000, 8000, 8000, 8000, 8000, 8000 };
    private static final int MAX_PATH_LENGTH = 255;
    private static final int CATALOG_LIMIT = 16 << 20;

    // download.js verified, resumable and chunk-repairing downloader.
    private static final int DOWNLOAD_ATTEMPTS = 5;
    private static final int DOWNLOAD_ATTEMPT_LIMIT = 50;
    private static final long DOWNLOAD_RETRY_MILLISECONDS = 3000;
    private static final long RESUME_OVERLAP = 64 * 1024;
    private static final long CHUNK_BYTES = 8 * 1024 * 1024;
    private static final int WRONG_RANGE_LIMIT = 3;
    private static final long SPEED_WINDOW_MILLISECONDS = 3000;

    private ModCatalog() {}

    static final class ModException extends Exception {
        final String code;
        final String detail;

        ModException(String code, String detail) {
            super(code + (detail != null ? ": " + detail : ""));
            this.code = code;
            this.detail = detail;
        }
    }

    private static final class Cancelled extends RuntimeException {
        Cancelled() {
            super("cancelled");
        }
    }

    static final class Chunk {
        final long size;
        final String sha256;

        Chunk(long size, String sha256) {
            this.size = size;
            this.sha256 = sha256;
        }
    }

    static final class ModFile {
        final String path;
        final long size;
        final String sha256;
        final String url;
        final List<Chunk> chunks;

        ModFile(String path, long size, String sha256, String url, List<Chunk> chunks) {
            this.path = path;
            this.size = size;
            this.sha256 = sha256;
            this.url = url;
            this.chunks = chunks;
        }
    }

    static final class ModEntry {
        String id, name, version, author, description, homepage, requires, unavailableEn, unavailableTr;
        boolean patch;
        long size;
        List<ModFile> files = new ArrayList<>();

        boolean unavailable() {
            return unavailableEn != null;
        }
    }

    static final class Catalog {
        final List<ModEntry> mods;
        final Map<String, ModEntry> byId;
        final String url;
        final long loadedAt;

        Catalog(List<ModEntry> mods, Map<String, ModEntry> byId, String url) {
            this.mods = mods;
            this.byId = byId;
            this.url = url;
            this.loadedAt = SystemClock.elapsedRealtime();
        }

        ModEntry find(String id) {
            return byId.get(id);
        }
    }

    static final class InstalledMod {
        String folder, id, name, version;
        boolean verified, patch;
        List<String> requires = new ArrayList<>();
    }

    static final class Progress {
        final String id;
        final long received, total;
        final double speed;

        Progress(String id, long received, long total, double speed) {
            this.id = id;
            this.received = received;
            this.total = total;
            this.speed = speed;
        }
    }

    interface DownloadsListener {
        void onProgress(Progress progress);

        void onInstalled(String id);

        void onError(String id, ModException error);

        void onStateChanged();
    }

    // ---------------------------------------------------------------------------------- config

    private static boolean secureUrl(URL url) {
        if ("https".equalsIgnoreCase(url.getProtocol()))
            return true;
        return "http".equalsIgnoreCase(url.getProtocol())
            && ("127.0.0.1".equals(url.getHost()) || "localhost".equals(url.getHost()));
    }

    /** An https address, or plain http to this device only, as the desktop launcher's requireSecureUrl. */
    static String secureUrl(String value) {
        if (value == null)
            return null;
        String trimmed = value.trim();
        if (trimmed.isEmpty())
            return null;
        try {
            URL url = new URL(trimmed);
            return secureUrl(url) ? trimmed : null;
        } catch (MalformedURLException e) {
            return null;
        }
    }

    static String catalogUrl(Context context) {
        String value = context.getString(R.string.zh_mods_url).trim();
        if (value.isEmpty())
            value = DEFAULT_URL;
        return secureUrl(value);
    }

    static byte[] publicKey(Context context) {
        String text = context.getString(R.string.zh_mods_pubkey).trim();
        if (text.isEmpty())
            text = DEFAULT_PUBKEY;
        try {
            byte[] raw = Base64.decode(text, Base64.DEFAULT);
            return raw != null && raw.length == 32 ? raw : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------------------------- catalog

    static Catalog loadCatalog(String url, byte[] publicKey) throws ModException {
        if (publicKey == null)
            throw new ModException("no-key", null);
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setUseCaches(false);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("Accept", "application/json");
            int status = c.getResponseCode();
            if (status < 200 || status > 299)
                throw new ModException("http", "HTTP " + status + " for " + url);
            String signatureText = c.getHeaderField("X-Signature");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buffer = new byte[16384];
                for (int n; (n = in.read(buffer)) > 0;) {
                    body.write(buffer, 0, n);
                    if (body.size() > CATALOG_LIMIT)
                        throw new ModException("bad-catalog", "the catalog is too large");
                }
            }
            byte[] bytes = body.toByteArray();
            if (signatureText == null || signatureText.trim().isEmpty())
                throw new ModException("bad-signature", "missing X-Signature");
            byte[] signature;
            try {
                signature = Base64.decode(signatureText.trim(), Base64.DEFAULT);
            } catch (IllegalArgumentException e) {
                throw new ModException("bad-signature", "invalid base64 signature");
            }
            if (!Ed25519.verify(publicKey, bytes, signature))
                throw new ModException("bad-signature", "invalid signature");
            return parseCatalog(bytes, url);
        } catch (ModException e) {
            throw e;
        } catch (IOException e) {
            throw new ModException("network", e.getMessage() != null ? e.getMessage() : e.toString());
        } finally {
            if (c != null)
                c.disconnect();
        }
    }

    private static ModException bad(String message) {
        return new ModException("bad-catalog", message);
    }

    private static Object field(JSONObject object, String name) {
        if (object == null || !object.has(name) || object.isNull(name))
            return null;
        return object.opt(name);
    }

    private static Object arrayValue(JSONArray array, int index) {
        if (array == null || array.length() <= index || array.isNull(index))
            return null;
        return array.opt(index);
    }

    private static String requireText(Object value, String description, boolean optional) throws ModException {
        if (optional && value == null)
            return null;
        if (value instanceof String && !((String) value).trim().isEmpty())
            return (String) value;
        throw bad(description + " is not text");
    }

    private static boolean matches(Pattern pattern, Object value) {
        return value instanceof String && pattern.matcher((String) value).matches();
    }

    private static long safeSize(Object value, String description) throws ModException {
        if (!(value instanceof Number))
            throw bad(description + " is not a size");
        double d = ((Number) value).doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d) || d < 0 || d > 9007199254740991.0 || d != Math.floor(d))
            throw bad(description + " is not a safe size");
        return (long) d;
    }

    private static String[] pathSegments(String relativePath, String description) throws ModException {
        if (!(relativePath instanceof String))
            throw bad(description + " is not a relative path inside a mod folder");
        String path = relativePath;
        if (path.isEmpty() || path.length() > MAX_PATH_LENGTH)
            throw bad(description + " " + path + " is not a relative path inside a mod folder");
        String[] segments = path.split("/", -1);
        if (segments.length == 0)
            throw bad(description + " " + path + " is not a relative path inside a mod folder");
        for (String segment : segments) {
            boolean valid = !segment.isEmpty()
                && segment.charAt(0) != '.' && segment.charAt(0) != ' '
                && segment.charAt(segment.length() - 1) != '.' && segment.charAt(segment.length() - 1) != ' '
                && !BAD_PATH_CHARS.matcher(segment).find()
                && !DEVICE_NAME.matcher(segment).matches();
            if (!valid)
                throw bad(description + " " + path + " is not a relative path inside a mod folder");
        }
        return segments;
    }

    private static String encodeUriComponent(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) {
            int c = b & 0xff;
            boolean safe = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || c == '-' || c == '_' || c == '.' || c == '!' || c == '~' || c == '*' || c == '\'' || c == '(' || c == ')';
            if (safe)
                out.append((char) c);
            else
                out.append('%').append(String.format(Locale.ROOT, "%02X", c));
        }
        return out.toString();
    }

    private static String fillTemplate(String template, String slug, String version, String path) {
        Matcher m = TEMPLATE.matcher(template);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String name = m.group(1);
            String value;
            if ("path".equals(name)) {
                StringBuilder encoded = new StringBuilder();
                String[] segments = path.split("/", -1);
                for (int i = 0; i < segments.length; i++) {
                    if (i > 0)
                        encoded.append('/');
                    encoded.append(encodeUriComponent(segments[i]));
                }
                value = encoded.toString();
            } else if ("slug".equals(name)) {
                value = encodeUriComponent(slug);
            } else if ("version".equals(name)) {
                value = encodeUriComponent(version);
            } else {
                value = encodeUriComponent("undefined");
            }
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static boolean sameOrigin(URL base, URL other) {
        String bp = base.getProtocol(), op = other.getProtocol();
        String bh = base.getHost(), oh = other.getHost();
        if (bp == null || op == null || bh == null || oh == null)
            return false;
        int bport = base.getPort() == -1 ? base.getDefaultPort() : base.getPort();
        int oport = other.getPort() == -1 ? other.getDefaultPort() : other.getPort();
        return bp.equalsIgnoreCase(op) && bh.equalsIgnoreCase(oh) && bport == oport;
    }

    private static ModFile parseFile(Object file, String slug, String version, JSONObject catalog, URL catalogUrl) throws ModException {
        Object filePath, size, sha256, chunks = null, address = null;
        boolean isArray = file instanceof JSONArray;
        if (isArray) {
            JSONArray array = (JSONArray) file;
            filePath = arrayValue(array, 0);
            size = arrayValue(array, 1);
            sha256 = arrayValue(array, 2);
            chunks = arrayValue(array, 3);
        } else if (file instanceof JSONObject) {
            JSONObject object = (JSONObject) file;
            filePath = field(object, "path");
            size = field(object, "size");
            sha256 = field(object, "sha256");
            chunks = field(object, "chunks");
            address = field(object, "url");
        } else {
            filePath = size = sha256 = null;
        }
        if (!(filePath instanceof String))
            throw bad(slug + " file path is not a relative path inside a mod folder");
        String path = (String) filePath;
        pathSegments(path, slug + " file");
        if (!path.toLowerCase(Locale.ROOT).endsWith(".big"))
            throw bad(slug + " file " + path + " is not a .big");
        if (!matches(SHA256_PATTERN, sha256))
            throw bad(slug + " file " + path + " has no size and sha256");
        long fileSize = safeSize(size, slug + " file " + path + " size");
        List<Chunk> chunkList = null;
        if (chunks != null) {
            if (!(chunks instanceof JSONArray))
                throw bad(slug + " file " + path + " has chunks that do not add up to it");
            JSONArray array = (JSONArray) chunks;
            chunkList = new ArrayList<>();
            long sum = 0;
            for (int i = 0; i < array.length(); i++) {
                Object item = arrayValue(array, i);
                if (!(item instanceof JSONObject))
                    throw bad(slug + " file " + path + " has chunks that do not add up to it");
                JSONObject chunk = (JSONObject) item;
                Object chunkSha = field(chunk, "sha256");
                Object chunkSizeValue = field(chunk, "size");
                long chunkSize = safeSize(chunkSizeValue, slug + " file " + path + " chunk size");
                if (chunkSize <= 0 || !matches(SHA256_PATTERN, chunkSha))
                    throw bad(slug + " file " + path + " has chunks that do not add up to it");
                try {
                    sum = Math.addExact(sum, chunkSize);
                } catch (ArithmeticException e) {
                    throw bad(slug + " file " + path + " has chunks that do not add up to it");
                }
                chunkList.add(new Chunk(chunkSize, (String) chunkSha));
            }
            if (sum != fileSize)
                throw bad(slug + " file " + path + " has chunks that do not add up to it");
        }
        String addressText = null;
        if (address instanceof String && !((String) address).isEmpty()) {
            addressText = (String) address;
        } else if (address != null && !(address instanceof String)) {
            throw bad(slug + " file " + path + " has no address");
        } else {
            Object filesTemplate = field(catalog, "files");
            if (filesTemplate instanceof String && !((String) filesTemplate).isEmpty())
                addressText = fillTemplate((String) filesTemplate, slug, version, path);
        }
        if (addressText == null || addressText.isEmpty())
            throw bad(slug + " file " + path + " has no address");
        URL fileUrl;
        try {
            fileUrl = new URL(catalogUrl, addressText);
        } catch (MalformedURLException e) {
            throw bad(slug + " file " + path + " has a bad address");
        }
        if (!sameOrigin(catalogUrl, fileUrl))
            throw bad(slug + " file " + path + " is served from " + fileUrl.getProtocol() + "://" + fileUrl.getAuthority()
                + ", not the catalog's host");
        return new ModFile(path, fileSize, (String) sha256, fileUrl.toExternalForm(), chunkList);
    }

    static Catalog parseCatalog(byte[] bytes, String url) throws ModException {
        JSONObject catalog;
        try {
            catalog = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw bad("the catalog is not JSON");
        }
        Object modsValue = field(catalog, "mods");
        if (!(modsValue instanceof JSONArray))
            throw bad("there is no mods list");
        URL catalogUrl;
        try {
            catalogUrl = new URL(url);
        } catch (MalformedURLException e) {
            throw bad("invalid catalog URL");
        }
        JSONArray modsArray = (JSONArray) modsValue;
        List<ModEntry> mods = new ArrayList<>();
        Map<String, ModEntry> byId = new HashMap<>();
        for (int i = 0; i < modsArray.length(); i++) {
            Object value = arrayValue(modsArray, i);
            if (!(value instanceof JSONObject))
                throw bad("mod entry " + i + " is not an object");
            JSONObject modJson = (JSONObject) value;
            Object slugValue = field(modJson, "slug");
            if (!matches(ID_PATTERN, slugValue))
                throw bad("slug " + String.valueOf(slugValue) + " is not a mod id");
            String slug = (String) slugValue;
            String name = requireText(field(modJson, "name"), slug + " name", false).trim();
            Object versionValue = field(modJson, "version");
            if (!matches(VERSION_PATTERN, versionValue))
                throw bad(slug + " version " + String.valueOf(versionValue) + " is not 1 to 32 characters without a comma, @ or space");
            String version = (String) versionValue;
            Object requiresValue = field(modJson, "requires");
            String requires = null;
            if (requiresValue != null) {
                if (!matches(REQUIRES_PATTERN, requiresValue))
                    throw bad(slug + " requires " + requiresValue + ", not id@version");
                requires = (String) requiresValue;
            }
            String unavailableEn = null, unavailableTr = null;
            Object reason = field(modJson, "unavailable_reason");
            if (reason != null) {
                if (!(reason instanceof JSONObject))
                    throw bad(slug + " unavailable reason is not an object");
                JSONObject reasonJson = (JSONObject) reason;
                unavailableEn = requireText(field(reasonJson, "en"), slug + " unavailable reason", false);
                unavailableTr = requireText(field(reasonJson, "tr"), slug + " unavailable reason", true);
            }
            Object filesValue = field(modJson, "files");
            if (!(filesValue instanceof JSONArray))
                throw bad(slug + " has no files list");
            JSONArray filesArray = (JSONArray) filesValue;
            List<ModFile> files = new ArrayList<>();
            long totalSize = 0;
            for (int f = 0; f < filesArray.length(); f++) {
                ModFile file = parseFile(arrayValue(filesArray, f), slug, version, catalog, catalogUrl);
                files.add(file);
                try {
                    totalSize = Math.addExact(totalSize, file.size);
                } catch (ArithmeticException e) {
                    throw bad(slug + " files are too large");
                }
            }
            ModEntry mod = new ModEntry();
            mod.id = slug;
            mod.name = name;
            mod.version = version;
            mod.author = requireText(field(modJson, "author"), slug + " author", true);
            mod.description = requireText(field(modJson, "description"), slug + " description", true);
            mod.homepage = requireText(field(modJson, "homepage"), slug + " homepage", true);
            Object patchValue = field(modJson, "patch");
            mod.patch = patchValue instanceof Boolean && (Boolean) patchValue;
            mod.requires = requires;
            mod.unavailableEn = unavailableEn;
            mod.unavailableTr = unavailableTr;
            mod.size = totalSize;
            mod.files = files;
            mods.add(mod);
            byId.put(mod.id, mod);
        }
        return new Catalog(mods, byId, url);
    }

    // ---------------------------------------------------------------------------------- installed mods and manifests

    static JSONObject readManifest(File folder) {
        File file = new File(folder, MOD_MANIFEST);
        if (!file.isFile() || file.length() > (1 << 20))
            return null;
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) > 0;) {
                body.write(buffer, 0, n);
                if (body.size() > (1 << 20))
                    return null;
            }
            Object parsed = new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8));
            return parsed instanceof JSONObject ? (JSONObject) parsed : null;
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    static boolean isCatalogFolder(File folder) {
        JSONObject manifest = readManifest(folder);
        if (manifest == null)
            return false;
        Object source = field(manifest, "source");
        return MOD_CATALOG_SOURCE.equals(source);
    }

    private static String manifestText(Object value) {
        return value instanceof String && !((String) value).trim().isEmpty() ? ((String) value).trim() : null;
    }

    private static String modSetId(String raw) {
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        StringBuilder id = new StringBuilder();
        for (int i = 0; i < bytes.length && id.length() < 32; i++) {
            char letter = Character.toLowerCase((char) (bytes[i] & 0xff));
            id.append((letter >= 'a' && letter <= 'z') || (letter >= '0' && letter <= '9') ? letter : '-');
        }
        if (id.length() == 0 || id.charAt(0) == '-')
            id.insert(0, 'm');
        return id.length() > 32 ? id.substring(0, 32) : id.toString();
    }

    static List<InstalledMod> listInstalled(File modsFolder) {
        List<InstalledMod> out = new ArrayList<>();
        File[] entries = modsFolder != null ? modsFolder.listFiles() : null;
        if (entries == null)
            return out;
        for (File entry : entries) {
            String folder = entry.getName();
            if (folder.startsWith(".") || !entry.isDirectory())
                continue;
            JSONObject manifest = readManifest(entry);
            InstalledMod mod = new InstalledMod();
            mod.folder = folder;
            Object manifestId = manifest != null ? field(manifest, "id") : null;
            mod.id = modSetId(manifestId instanceof String && !((String) manifestId).isEmpty() ? (String) manifestId : folder);
            mod.name = manifest != null ? manifestText(field(manifest, "name")) : null;
            if (mod.name == null)
                mod.name = folder;
            mod.version = manifest != null ? manifestText(field(manifest, "version")) : null;
            Object patchValue = manifest != null ? field(manifest, "patch") : null;
            mod.patch = patchValue instanceof Boolean && (Boolean) patchValue;
            mod.verified = manifest != null && MOD_CATALOG_SOURCE.equals(field(manifest, "source"));
            if (manifest != null) {
                Object requires = field(manifest, "requires");
                if (requires instanceof String) {
                    String base = ((String) requires).split("@", -1)[0].trim();
                    if (!base.isEmpty())
                        mod.requires.add(base);
                } else if (requires instanceof JSONArray) {
                    JSONArray array = (JSONArray) requires;
                    for (int i = 0; i < array.length(); i++) {
                        Object item = arrayValue(array, i);
                        if (item instanceof String && !((String) item).trim().isEmpty())
                            mod.requires.add(((String) item).trim());
                    }
                }
            }
            out.add(mod);
        }
        Collections.sort(out, (a, b) -> a.name.compareToIgnoreCase(b.name));
        return out;
    }

    static InstalledMod findCatalogInstalled(Catalog catalog, List<InstalledMod> installed, String id) {
        for (InstalledMod mod : installed)
            if (mod.verified && id.equals(mod.id))
                return mod;
        return null;
    }

    // ---------------------------------------------------------------------------------- install / recovery

    static List<ModEntry> requiredMods(ModEntry mod, Catalog catalog, List<InstalledMod> installed) throws ModException {
        List<ModEntry> order = new ArrayList<>();
        List<String> chain = new ArrayList<>();
        chain.add(mod.id);
        visitRequirements(mod, catalog, installed, order, chain);
        return order;
    }

    private static void visitRequirements(ModEntry mod, Catalog catalog, List<InstalledMod> installed,
        List<ModEntry> order, List<String> chain) throws ModException {
        if (mod.requires == null)
            return;
        String id = mod.requires.split("@", -1)[0];
        if (id.isEmpty() || hasInstalled(installed, id))
            return;
        ModEntry base = catalog.find(id);
        if (base == null)
            throw new ModException("mod-not-in-catalog", id);
        for (ModEntry existing : order)
            if (existing.id.equals(base.id))
                return;
        if (!chain.contains(base.id)) {
            chain.add(base.id);
            visitRequirements(base, catalog, installed, order, chain);
            chain.remove(chain.size() - 1);
            order.add(base);
        }
    }

    private static boolean hasInstalled(List<InstalledMod> installed, String id) {
        for (InstalledMod mod : installed)
            if (id.equals(mod.id) || id.equalsIgnoreCase(mod.folder))
                return true;
        return false;
    }

    static void recoverReplacedMods(File modsFolder) throws ModException {
        File stagingRoot = new File(modsFolder, STAGING_DIRECTORY);
        if (!stagingRoot.isDirectory())
            return;
        File[] entries = stagingRoot.listFiles();
        if (entries == null)
            return;
        for (File old : entries) {
            Matcher m = REPLACED_PATTERN.matcher(old.getName());
            if (!m.matches())
                continue;
            String id = m.group(1);
            File target = new File(modsFolder, id);
            if (!target.exists()) {
                moveModFolder(old, target, id);
            } else if (isCatalogFolder(target)) {
                deleteTree(old);
            }
        }
    }

    static void removeStaleDownloads(File modsFolder, Catalog catalog) {
        File stagingRoot = new File(modsFolder, STAGING_DIRECTORY);
        if (!stagingRoot.isDirectory())
            return;
        Set<String> resumable = new HashSet<>();
        for (ModEntry mod : catalog.mods)
            resumable.add(mod.id + "-" + mod.version);
        File[] entries = stagingRoot.listFiles();
        if (entries == null)
            return;
        for (File entry : entries) {
            if (!resumable.contains(entry.getName()) && !REPLACED_PATTERN.matcher(entry.getName()).matches())
                deleteTree(entry);
        }
    }

    static void removeMod(File modsFolder, String id) throws ModException {
        if (ZeroHourActivity.running)
            throw new ModException("game-running", null);
        if (id == null || !ID_PATTERN.matcher(id).matches())
            throw new ModException("bad-catalog", id + " is not a mod id");
        File target = new File(modsFolder, id);
        if (!isCatalogFolder(target))
            throw new ModException("mod-not-catalog", id);
        if (!deleteTree(target))
            throw new ModException("write-failed", id);
    }

    private static boolean deleteTree(File file) {
        if (file == null || !file.exists())
            return true;
        if (file.isDirectory() && !isSymlink(file)) {
            File[] children = file.listFiles();
            if (children != null)
                for (File child : children)
                    deleteTree(child);
        }
        try {
            return file.delete();
        } catch (SecurityException e) {
            return false;
        }
    }

    private static boolean isSymlink(File file) {
        try {
            File parent = file.getParentFile();
            if (parent == null)
                return false;
            return !file.getCanonicalFile().equals(new File(parent.getCanonicalFile(), file.getName()));
        } catch (IOException e) {
            return false;
        }
    }

    private static void collectModFiles(File root, File folder, List<String> out) {
        File[] children = folder.listFiles();
        if (children == null)
            return;
        for (File child : children) {
            if (child.isDirectory() && !isSymlink(child)) {
                collectModFiles(root, child, out);
            } else if (child.isFile()) {
                String relative = root.toPath().relativize(child.toPath()).toString();
                out.add(relative.replace(File.separatorChar, '/'));
            }
        }
    }

    private static boolean renameWithRetries(File from, File to, String name) {
        if (from.renameTo(to))
            return true;
        for (long delay : MOVE_RETRY_DELAYS) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (!from.exists() || to.exists())
                return false;
            if (from.renameTo(to))
                return true;
        }
        return false;
    }

    private static void moveModFolder(File from, File to, String name) throws ModException {
        if (from.renameTo(to))
            return;
        if (!from.isDirectory())
            throw new ModException("mod-locked", name);
        List<String> files = new ArrayList<>();
        collectModFiles(from, from, files);
        Collections.sort(files, (first, second) -> (first.equals(MOD_MANIFEST) ? 1 : 0) - (second.equals(MOD_MANIFEST) ? 1 : 0));
        List<String> moved = new ArrayList<>();
        try {
            for (String relative : files) {
                File source = resolve(from, relative);
                File destination = resolve(to, relative);
                ensureParent(destination, relative);
                if (!renameWithRetries(source, destination, name))
                    throw new ModException("mod-locked", name);
                moved.add(relative);
            }
        } catch (ModException e) {
            for (String relative : moved) {
                File source = resolve(from, relative);
                File destination = resolve(to, relative);
                if (!source.exists() && !destination.renameTo(source)) {
                    try {
                        source.getParentFile().mkdirs();
                        destination.renameTo(source);
                    } catch (SecurityException ignored) {
                    }
                }
            }
            deleteTree(to);
            throw e;
        }
        deleteTree(from);
    }

    private static void writeManifest(File staging, ModEntry mod) throws ModException {
        JSONObject manifest = new JSONObject();
        try {
            manifest.put("id", mod.id);
            manifest.put("name", mod.name);
            manifest.put("version", mod.version);
            manifest.put("author", mod.author != null ? mod.author : "");
            manifest.put("homepage", mod.homepage != null ? mod.homepage : "");
            manifest.put("patch", mod.patch);
            manifest.put("requires", mod.requires != null ? mod.requires : "");
            manifest.put("source", MOD_CATALOG_SOURCE);
        } catch (JSONException e) {
            throw new ModException("write-failed", MOD_MANIFEST);
        }
        String json;
        try {
            json = manifest.toString(2);
        } catch (JSONException e) {
            throw new ModException("write-failed", MOD_MANIFEST);
        }
        File file = new File(staging, MOD_MANIFEST);
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new ModException("write-failed", MOD_MANIFEST);
        }
    }

    private static File resolve(File base, String relativePath) {
        String[] segments = relativePath.split("/", -1);
        File current = base;
        for (String segment : segments)
            current = new File(current, segment);
        return current;
    }

    private static void ensureParent(File file, String description) throws ModException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new ModException("write-failed", description);
    }

    private static long partialSize(File file) {
        return file.isFile() ? file.length() : 0;
    }

    private static void deleteFile(File file) {
        try {
            if (file.exists())
                file.delete();
        } catch (SecurityException ignored) {
        }
    }

    private static String sha256File(File file) throws IOException {
        return hashFile(file, null).sha256;
    }

    private static final class DiskHash {
        final String sha256;
        final List<String> chunkHashes;

        DiskHash(String sha256, List<String> chunkHashes) {
            this.sha256 = sha256;
            this.chunkHashes = chunkHashes;
        }
    }

    private static DiskHash hashFile(File file, List<Chunk> chunks) throws IOException {
        MessageDigest whole;
        try {
            whole = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        MessageDigest part = null;
        List<String> chunkHashes = null;
        if (chunks != null) {
            try {
                part = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IOException(e);
            }
            chunkHashes = new ArrayList<>();
        }
        long filled = 0;
        int chunkIndex = 0;
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0;) {
                whole.update(buffer, 0, n);
                if (part != null) {
                    int offset = 0;
                    while (offset < n && part != null) {
                        if (chunkIndex >= chunks.size()) {
                            part = null;
                            break;
                        }
                        long want = chunks.get(chunkIndex).size;
                        int take = (int) Math.min((long) (n - offset), want - filled);
                        part.update(buffer, offset, take);
                        offset += take;
                        filled += take;
                        if (filled == want) {
                            chunkHashes.add(Transfer.hex(part.digest()));
                            part.reset();
                            filled = 0;
                            chunkIndex++;
                        }
                    }
                }
            }
        }
        if (part != null && filled > 0)
            chunkHashes.add(Transfer.hex(part.digest()));
        return new DiskHash(Transfer.hex(whole.digest()), chunkHashes);
    }

    private static long chunkStart(List<Chunk> chunks, int index) {
        long start = 0;
        for (int i = 0; i < index; i++)
            start += chunks.get(i).size;
        return start;
    }

    // ---------------------------------------------------------------------------------- verified downloads

    private interface ByteReporter {
        void report(long received);
    }

    private static final class DownloadError extends Exception {
        final boolean retry;
        final int status;

        DownloadError(String message, boolean retry, int status) {
            super(message);
            this.retry = retry;
            this.status = status;
        }
    }

    private static final class StreamResult {
        final long received;

        StreamResult(long received) {
            this.received = received;
        }
    }

    private static final class AttemptState {
        final List<Long> seams = new ArrayList<>();
        int wrongRanges;
    }

    private static final class Wrong {
        final List<Long> seams;
        final int attempts;
        final String reason;
        final long onDisk;
        final DiskHash disk;

        Wrong(List<Long> seams, int attempts, String reason, long onDisk, DiskHash disk) {
            this.seams = seams;
            this.attempts = attempts;
            this.reason = reason;
            this.onDisk = onDisk;
            this.disk = disk;
        }
    }

    private static final class Cancellation {
        volatile boolean cancelled;
        volatile HttpURLConnection connection;

        void cancel() {
            cancelled = true;
            HttpURLConnection c = connection;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
            }
        }

        boolean isCancelled() {
            return cancelled;
        }

        void attach(HttpURLConnection c) {
            connection = c;
            if (cancelled) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
                throw new Cancelled();
            }
        }

        void detach(HttpURLConnection c) {
            if (connection == c)
                connection = null;
        }
    }

    private static final class SpeedMeter {
        private final List<long[]> samples = new ArrayList<>();

        synchronized double sample(long received) {
            long at = SystemClock.elapsedRealtime();
            samples.add(new long[] { at, received });
            while (samples.size() > 2 && at - samples.get(1)[0] >= SPEED_WINDOW_MILLISECONDS)
                samples.remove(0);
            long[] first = samples.get(0);
            return at > first[0] ? ((received - first[1]) * 1000.0) / (at - first[0]) : 0;
        }
    }

    private static void checkCancelled(Cancellation cancel, Chain chain) {
        if ((cancel != null && cancel.isCancelled()) || (chain != null && chain.cancelled))
            throw new Cancelled();
    }

    private static void sleepCancellable(long milliseconds, Cancellation cancel, Chain chain) {
        long until = SystemClock.elapsedRealtime() + milliseconds;
        while (true) {
            checkCancelled(cancel, chain);
            long left = until - SystemClock.elapsedRealtime();
            if (left <= 0)
                return;
            try {
                Thread.sleep(Math.min(left, 100));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Cancelled();
            }
        }
    }

    private static HttpURLConnection openFileConnection(String url, long rangeStart, Cancellation cancel) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("Accept-Encoding", "identity");
        if (rangeStart >= 0)
            c.setRequestProperty("Range", "bytes=" + rangeStart + "-");
        try {
            cancel.attach(c);
        } catch (RuntimeException e) {
            c.disconnect();
            throw e;
        }
        return c;
    }

    private static StreamResult downloadRest(String url, File target, ModFile expected, ByteReporter reporter,
        Cancellation cancel, Chain chain, AttemptState state) throws DownloadError, ModException {
        checkCancelled(cancel, chain);
        long received = partialSize(target);
        if (received == expected.size) {
            if (expected.size == 0 && !target.exists()) {
                try {
                    if (!target.createNewFile())
                        throw new ModException("write-failed", expected.path);
                } catch (IOException e) {
                    throw new ModException("write-failed", expected.path);
                }
            }
            try {
                if (sha256File(target).equals(expected.sha256)) {
                    reporter.report(received);
                    return new StreamResult(received);
                }
            } catch (IOException e) {
                throw new ModException("write-failed", expected.path);
            }
        }
        if (expected.size == 0)
            throw new ModException("download-mismatch", expected.path);
        if (received >= expected.size)
            received = 0;
        long start = Math.max(0, received - RESUME_OVERLAP);
        boolean ranged = received > 0;
        HttpURLConnection c = null;
        try {
            c = openFileConnection(url, ranged ? start : -1, cancel);
            int status = c.getResponseCode();
            String contentRange = c.getHeaderField("Content-Range");
            if (status == 416) {
                deleteFile(target);
                throw new DownloadError("HTTP 416", true, 416);
            }
            if (status < 200 || status > 299)
                throw new DownloadError("HTTP " + status, status >= 500 || status == 429, status);
            if (status == 206 && (contentRange == null || !contentRange.startsWith("bytes " + start + "-"))) {
                state.wrongRanges++;
                if (state.wrongRanges == WRONG_RANGE_LIMIT) {
                    state.wrongRanges = 0;
                    deleteFile(target);
                }
                throw new DownloadError("Content-Range " + contentRange + " for bytes=" + start + "-", true, status);
            }
            state.wrongRanges = 0;
            String lengthHeader = c.getHeaderField("Content-Length");
            if (status == 200 && received > 0 && lengthHeader != null) {
                long length;
                try {
                    length = Long.parseLong(lengthHeader.trim());
                } catch (NumberFormatException e) {
                    length = -1;
                }
                if (length != expected.size)
                    throw new DownloadError("HTTP 200 of " + lengthHeader + " bytes for bytes=" + start + "-", true, status);
            }
            if (status != 206 && start > 0) {
                received = 0;
                start = 0;
            }
            if (received > 0)
                state.seams.add(received);
            final boolean truncate = received == 0;
            RandomAccessFile file;
            try {
                file = new RandomAccessFile(target, "rw");
            } catch (IOException e) {
                throw new ModException("write-failed", expected.path);
            }
            long position = start;
            int reportedStep = -1;
            try {
                try {
                    if (truncate)
                        file.setLength(0);
                    file.seek(start);
                } catch (IOException e) {
                    throw new ModException("write-failed", expected.path);
                }
                try (InputStream in = c.getInputStream()) {
                    byte[] buffer = new byte[1 << 16];
                    while (true) {
                        checkCancelled(cancel, chain);
                        int n;
                        try {
                            n = in.read(buffer);
                        } catch (IOException e) {
                            if (cancel.isCancelled() || (chain != null && chain.cancelled))
                                throw new Cancelled();
                            throw new DownloadError(e.getMessage() != null ? e.getMessage() : e.toString(), true, 0);
                        }
                        if (n <= 0)
                            break;
                        try {
                            file.write(buffer, 0, n);
                        } catch (IOException e) {
                            throw new ModException("write-failed", expected.path);
                        }
                        position += n;
                        int step = expected.size > 0 ? (int) Math.min(100L, (long) Math.floor(position * 100.0 / expected.size)) : 100;
                        if (step != reportedStep) {
                            reportedStep = step;
                            reporter.report(position);
                        }
                        if (position > expected.size)
                            break;
                    }
                } catch (IOException e) {
                    if (cancel.isCancelled() || (chain != null && chain.cancelled))
                        throw new Cancelled();
                    throw new DownloadError(e.getMessage() != null ? e.getMessage() : e.toString(), true, 0);
                }
                if (position < expected.size)
                    throw new DownloadError("ended at " + position + " of " + expected.size + " bytes", true, 0);
                return new StreamResult(position);
            } finally {
                try {
                    file.close();
                } catch (IOException ignored) {
                }
            }
        } catch (IOException e) {
            if (cancel.isCancelled() || (chain != null && chain.cancelled))
                throw new Cancelled();
            throw new DownloadError(e.getMessage() != null ? e.getMessage() : e.toString(), true, 0);
        } finally {
            if (c != null) {
                cancel.detach(c);
                c.disconnect();
            }
        }
    }

    private static Wrong downloadOnce(String url, File target, ModFile expected, ByteReporter reporter,
        Cancellation cancel, Chain chain) throws ModException {
        int stalled = 0;
        int attempts = 0;
        AttemptState state = new AttemptState();
        while (true) {
            checkCancelled(cancel, chain);
            attempts++;
            long before = partialSize(target);
            try {
                StreamResult result = downloadRest(url, target, expected, reporter, cancel, chain, state);
                if (result.received == expected.size) {
                    DiskHash hash;
                    try {
                        hash = hashFile(target, expected.chunks);
                    } catch (IOException e) {
                        throw new ModException("download-failed", expected.path + " (" + describe(e) + ")");
                    }
                    if (hash.sha256.equals(expected.sha256))
                        return null;
                    return new Wrong(state.seams, attempts, "sha256", result.received, hash);
                }
                return new Wrong(state.seams, attempts, result.received + " / " + expected.size + " bytes",
                    result.received, null);
            } catch (Cancelled e) {
                throw e;
            } catch (DownloadError e) {
                checkCancelled(cancel, chain);
                long after = partialSize(target);
                stalled = after > before ? 0 : stalled + 1;
                String reason = (e.getMessage() != null ? e.getMessage() : "download error")
                    + " at " + after + " / " + expected.size + " bytes";
                if (!e.retry || stalled == DOWNLOAD_ATTEMPTS || attempts == DOWNLOAD_ATTEMPT_LIMIT) {
                    if (e.status == 404)
                        throw new ModException("mod-moved", expected.path);
                    throw new ModException("download-failed", expected.path + " (" + reason + ")");
                }
                sleepCancellable(DOWNLOAD_RETRY_MILLISECONDS * Math.max(stalled, 1), cancel, chain);
            } catch (ModException e) {
                throw e;
            }
        }
    }

    private static boolean repairChunks(String url, File target, ModFile expected, List<String> onDiskChunks,
        Cancellation cancel, Chain chain) throws ModException {
        if (expected.chunks == null || onDiskChunks == null)
            return false;
        List<Integer> wrong = new ArrayList<>();
        int max = Math.max(onDiskChunks.size(), expected.chunks.size());
        for (int i = 0; i < max; i++) {
            String a = i < onDiskChunks.size() ? onDiskChunks.get(i) : null;
            String b = i < expected.chunks.size() ? expected.chunks.get(i).sha256 : null;
            if (a == null || !a.equals(b))
                wrong.add(i);
        }
        File temp = new File(target.getPath() + ".repair");
        try {
            for (int index : wrong) {
                if (index >= expected.chunks.size())
                    return false;
                checkCancelled(cancel, chain);
                Chunk chunk = expected.chunks.get(index);
                long start = chunkStart(expected.chunks, index);
                long end = start + chunk.size - 1;
                String range = "bytes=" + start + "-" + end;
                String wantedRange = "bytes " + start + "-" + end + "/" + expected.size;
                HttpURLConnection c = null;
                try {
                    c = openFileConnection(url, -1, cancel);
                    c.setRequestProperty("Range", range);
                    int status = c.getResponseCode();
                    if (status != 206 || !wantedRange.equals(c.getHeaderField("Content-Range")))
                        return false;
                    MessageDigest sha;
                    try {
                        sha = MessageDigest.getInstance("SHA-256");
                    } catch (NoSuchAlgorithmException e) {
                        return false;
                    }
                    long got = 0;
                    try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(temp)) {
                        byte[] buffer = new byte[1 << 16];
                        while (true) {
                            checkCancelled(cancel, chain);
                            int n = in.read(buffer);
                            if (n <= 0)
                                break;
                            if (got + n > chunk.size)
                                return false;
                            out.write(buffer, 0, n);
                            sha.update(buffer, 0, n);
                            got += n;
                        }
                    }
                    if (got != chunk.size || !Transfer.hex(sha.digest()).equals(chunk.sha256))
                        return false;
                    checkCancelled(cancel, chain);
                    try (RandomAccessFile file = new RandomAccessFile(target, "rw");
                         InputStream in = new FileInputStream(temp)) {
                        file.seek(start);
                        byte[] buffer = new byte[1 << 16];
                        long copied = 0;
                        for (int n; copied < chunk.size && (n = in.read(buffer, 0, (int) Math.min(buffer.length, chunk.size - copied))) > 0;) {
                            file.write(buffer, 0, n);
                            copied += n;
                        }
                        if (copied != chunk.size)
                            return false;
                    }
                } catch (Cancelled e) {
                    throw e;
                } catch (IOException e) {
                    if (cancel.isCancelled() || (chain != null && chain.cancelled))
                        throw new Cancelled();
                    return false;
                } finally {
                    if (c != null) {
                        cancel.detach(c);
                        c.disconnect();
                    }
                }
            }
            try {
                return hashFile(target, expected.chunks).sha256.equals(expected.sha256);
            } catch (IOException e) {
                return false;
            }
        } finally {
            deleteFile(temp);
        }
    }

    private static void truncateTo(File target, long length) throws ModException {
        try (RandomAccessFile file = new RandomAccessFile(target, "rw")) {
            file.setLength(length);
        } catch (IOException e) {
            throw new ModException("write-failed", target.getName());
        }
    }

    private static void downloadVerified(String url, File target, ModFile expected, ByteReporter reporter,
        Cancellation cancel, Chain chain) throws ModException {
        Wrong wrong = downloadOnce(url, target, expected, reporter, cancel, chain);
        if (wrong == null)
            return;
        if (expected.chunks != null && wrong.onDisk == expected.size && wrong.disk != null
            && repairChunks(url, target, expected, wrong.disk.chunkHashes, cancel, chain))
            return;
        if (!wrong.seams.isEmpty()) {
            truncateTo(target, wrong.seams.get(0));
            wrong = downloadOnce(url, target, expected, reporter, cancel, chain);
            if (wrong == null)
                return;
        }
        deleteFile(target);
        wrong = downloadOnce(url, target, expected, reporter, cancel, chain);
        if (wrong == null)
            return;
        deleteFile(target);
        throw new ModException("download-mismatch", expected.path);
    }

    private static String describe(Throwable t) {
        return t.getMessage() != null ? t.getMessage() : t.toString();
    }

    private static long neededSpace(File staging, ModEntry mod) {
        long need = 0;
        for (ModFile file : mod.files) {
            File destination = resolve(staging, file.path);
            long have = destination.isFile() ? destination.length() : 0;
            if (have == file.size)
                continue;
            long add = have > 0 && have < file.size ? file.size - have : file.size;
            if (Long.MAX_VALUE - need < add)
                return Long.MAX_VALUE;
            need += add;
        }
        return need;
    }

    private static void copyUnchanged(File installed, File destination, ModFile file, ByteReporter reporter,
        Cancellation cancel, Chain chain) throws ModException {
        if (destination.exists() || !installed.isFile() || installed.length() != file.size)
            return;
        try {
            if (!sha256File(installed).equals(file.sha256))
                return;
        } catch (IOException e) {
            return;
        }
        checkCancelled(cancel, chain);
        ensureParent(destination, file.path);
        long copied = 0, lastReport = 0;
        try (InputStream in = new FileInputStream(installed); OutputStream out = new FileOutputStream(destination)) {
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0;) {
                checkCancelled(cancel, chain);
                out.write(buffer, 0, n);
                copied += n;
                long now = SystemClock.elapsedRealtime();
                if (now - lastReport > 250) {
                    lastReport = now;
                    reporter.report(copied);
                }
            }
        } catch (IOException e) {
            throw new ModException("write-failed", file.path);
        }
        reporter.report(copied);
    }

    private static void installMod(ModEntry mod, File modsFolder, Entry entry, Chain chain) throws ModException {
        if (mod.unavailableEn != null)
            throw new ModException("mod-unavailable", mod.name);
        File target = new File(modsFolder, mod.id);
        if (target.exists() && !isCatalogFolder(target))
            throw new ModException("mod-local-exists", mod.id);
        if (!modsFolder.isDirectory() && !modsFolder.mkdirs())
            throw new ModException("write-failed", modsFolder.getName());
        File stagingRoot = new File(modsFolder, STAGING_DIRECTORY);
        if (!stagingRoot.isDirectory() && !stagingRoot.mkdirs())
            throw new ModException("write-failed", STAGING_DIRECTORY);
        File staging = new File(stagingRoot, mod.id + "-" + mod.version);
        if (!staging.isDirectory() && !staging.mkdirs())
            throw new ModException("write-failed", staging.getName());
        long need = neededSpace(staging, mod);
        if (need > 0) {
            long available;
            try {
                available = new StatFs(modsFolder.getAbsolutePath()).getAvailableBytes();
            } catch (RuntimeException e) {
                available = Long.MAX_VALUE;
            }
            if (available < need + (32L << 20)) {
                String size = Transfer.size(need);
                throw new ModException("no-space", size);
            }
        }
        long finished = 0;
        for (ModFile file : mod.files) {
            checkCancelled(entry.cancel, chain);
            pathSegments(file.path, mod.id + " file");
            File destination = resolve(staging, file.path);
            ensureParent(destination, file.path);
            File installedFile = resolve(target, file.path);
            final long baseFinished = finished;
            ByteReporter reporter = new ByteReporter() {
                @Override
                public void report(long received) {
                    entry.report(baseFinished + received);
                }
            };
            copyUnchanged(installedFile, destination, file, reporter, entry.cancel, chain);
            try {
                downloadVerified(file.url, destination, file, reporter, entry.cancel, chain);
            } catch (ModException e) {
                if ("mod-moved".equals(e.code))
                    throw new ModException("mod-moved", mod.name);
                throw e;
            }
            finished += file.size;
            entry.report(finished);
        }
        writeManifest(staging, mod);
        long now = System.currentTimeMillis();
        File old = new File(stagingRoot, mod.id + "-replaced-" + now);
        while (old.exists())
            old = new File(stagingRoot, mod.id + "-replaced-" + (++now));
        boolean replacing = target.exists();
        if (replacing) {
            if (ZeroHourActivity.running)
                throw new ModException("mod-in-use", mod.name);
            moveModFolder(target, old, mod.name);
        }
        try {
            moveModFolder(staging, target, mod.name);
        } catch (ModException e) {
            if (replacing) {
                try {
                    moveModFolder(old, target, mod.name);
                } catch (ModException restore) {
                    throw new ModException("mod-locked", mod.name);
                }
            }
            throw e;
        }
        deleteTree(old);
    }

    // ---------------------------------------------------------------------------------- concurrent installs

    private static final class Chain {
        final String targetId;
        volatile boolean cancelled;
        volatile Entry active;

        Chain(String targetId) {
            this.targetId = targetId;
        }

        void cancel() {
            cancelled = true;
            Entry current = active;
            if (current != null)
                current.cancel.cancel();
        }
    }

    private static final class Entry {
        final ModEntry mod;
        final Chain chain;
        final Cancellation cancel = new Cancellation();
        final SpeedMeter speed = new SpeedMeter();
        final CountDownLatch done = new CountDownLatch(1);
        volatile Progress progress;
        volatile boolean ok;
        private volatile long lastReported = -1;
        private DownloadsListener listener;

        Entry(ModEntry mod, Chain chain, DownloadsListener listener) {
            this.mod = mod;
            this.chain = chain;
            this.listener = listener;
            this.progress = new Progress(mod.id, 0, mod.size, 0);
        }

        void report(long received) {
            if (received == lastReported)
                return;
            lastReported = received;
            Progress next = new Progress(mod.id, received, mod.size, speed.sample(received));
            progress = next;
            listener.onProgress(next);
        }
    }

    static final class Downloads {
        private final DownloadsListener listener;
        private final Map<String, Entry> running = new LinkedHashMap<>();
        private final Map<String, Chain> chains = new HashMap<>();

        Downloads(DownloadsListener listener) {
            this.listener = listener;
        }

        synchronized boolean hasAny() {
            return !running.isEmpty() || !chains.isEmpty();
        }

        synchronized boolean isBusy(String id) {
            return running.containsKey(id) || chains.containsKey(id);
        }

        synchronized Progress progress(String id) {
            Entry entry = running.get(id);
            return entry != null ? entry.progress : null;
        }

        void cancel(String id) {
            Entry entry;
            synchronized (this) {
                entry = running.get(id);
            }
            if (entry != null)
                entry.cancel.cancel();
        }

        void installWithRequirements(final ModEntry target, final Catalog catalog, final File modsFolder) {
            File targetFolder = new File(modsFolder, target.id);
            if (targetFolder.exists() && ZeroHourActivity.running) {
                listener.onError(target.id, new ModException("game-running", null));
                return;
            }
            final Chain chain = new Chain(target.id);
            synchronized (this) {
                if (chains.containsKey(target.id) || running.containsKey(target.id))
                    return;
                chains.put(target.id, chain);
            }
            listener.onStateChanged();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        try {
                            recoverReplacedMods(modsFolder);
                        } catch (ModException e) {
                            listener.onError(target.id, e);
                            return;
                        }
                        if (chain.cancelled)
                            return;
                        List<InstalledMod> installed = listInstalled(modsFolder);
                        List<ModEntry> bases = requiredMods(target, catalog, installed);
                        for (ModEntry base : bases) {
                            if (chain.cancelled)
                                return;
                            if (!installTracked(base, modsFolder, chain))
                                return;
                        }
                        if (chain.cancelled)
                            return;
                        installTracked(target, modsFolder, chain);
                    } catch (ModException e) {
                        listener.onError(target.id, e);
                    } catch (Exception e) {
                        listener.onError(target.id, new ModException("install-failed", describe(e)));
                    } finally {
                        synchronized (Downloads.this) {
                            chains.remove(target.id);
                        }
                        listener.onStateChanged();
                    }
                }
            }, "zh-mod-" + target.id).start();
        }

        private boolean installTracked(final ModEntry mod, final File modsFolder, final Chain chain) {
            Entry entry;
            boolean created = false;
            synchronized (this) {
                Entry existing = running.get(mod.id);
                if (existing != null) {
                    entry = existing;
                } else {
                    entry = new Entry(mod, chain, listener);
                    running.put(mod.id, entry);
                    chain.active = entry;
                    if (chain.cancelled)
                        entry.cancel.cancel();
                    created = true;
                }
            }
            if (!created) {
                while (true) {
                    if (chain.cancelled)
                        return false;
                    try {
                        if (entry.done.await(200, TimeUnit.MILLISECONDS))
                            return entry.ok;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
            entry.report(0);
            listener.onStateChanged();
            boolean ok = false;
            try {
                installMod(mod, modsFolder, entry, chain);
                ok = true;
                entry.ok = true;
                listener.onInstalled(mod.id);
            } catch (Cancelled e) {
                ok = false;
            } catch (ModException e) {
                listener.onError(mod.id, e);
            } catch (Exception e) {
                listener.onError(mod.id, new ModException("install-failed", describe(e)));
            } finally {
                synchronized (this) {
                    if (running.get(mod.id) == entry)
                        running.remove(mod.id);
                    if (chain.active == entry)
                        chain.active = null;
                }
                entry.done.countDown();
                listener.onStateChanged();
            }
            return ok;
        }
    }
}
