package net.onlinewatch;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Session;
import net.minecraft.client.options.ServerListEntry;
import net.ornithemc.osl.entrypoints.api.client.ClientModInitializer;
import net.ornithemc.osl.lifecycle.api.client.MinecraftClientEvents;
import net.ornithemc.osl.networking.api.client.ClientConnectionEvents;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Online Watch for Minecraft 1.8.9 on Fabric (Ornithe, as in OneClient's 1.8.9 Fabric instances):
 * the same behaviour as the mod for the new versions. One mod for
 * every watched account. Whoever plays with it, on whichever watched account, sends a signed code
 * for that account into ONE shared message in a hidden Discord channel: once when connecting to
 * Hypixel (an internal server switch stays on the same connection and sends nothing) and once when
 * leaving (disconnecting or closing the game).
 *
 * The message content is {"<account>": {"join": code, "leave": code}, ...}: the mod reads it,
 * changes only its own account's entry and writes it back, so the accounts never overwrite each
 * other. The webhook, the message id and every account's key are built into the jar by the GitHub
 * workflow (onlinewatch.properties); the jar is only handed out in the hidden channel.
 *
 * Java 8: no java.net.http (HttpURLConnection instead), no HexFormat (hex by hand), and the old
 * Gson that Minecraft 1.8.9 ships (new JsonParser().parse, not JsonParser.parseString). The
 * connection and shutdown events come from the Ornithe Standard Libraries (OSL).
 */
public class OnlineWatch implements ClientModInitializer {
	public static final String MODID = "onlinewatch";
	private static final Logger LOG = LogManager.getLogger("OnlineWatch");
	private static final Charset UTF8 = Charset.forName("UTF-8");
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final char[] HEX = "0123456789abcdef".toCharArray();

	private String webhook;
	private String message;
	private final Map<String, byte[]> keys = new HashMap<String, byte[]>();

	// the account on Hypixel right now (null when not connected there) and its join code
	private String current;
	private String currentId;
	private String joinCode;

	@Override
	public void initClient() {
		Properties p = new Properties();
		InputStream in = OnlineWatch.class.getResourceAsStream("/onlinewatch.properties");
		if (in == null) {
			LOG.warn("Online Watch: no onlinewatch.properties in the jar, nothing will be sent");
			return;
		}
		try {
			p.load(in);
		} catch (Exception e) {
			LOG.warn("Online Watch: could not read its settings", e);
			return;
		} finally {
			try { in.close(); } catch (Exception ignored) { }
		}
		webhook = p.getProperty("webhook", "").split("\\?")[0];
		message = p.getProperty("message", "");
		for (String name : p.getProperty("players", "").split(",")) {
			String n = name.trim().toLowerCase(Locale.ROOT);
			String key = p.getProperty("key." + n, "");
			if (!n.isEmpty() && !key.isEmpty()) {
				keys.put(n, unhex(key));
			}
		}
		if (webhook.isEmpty() || message.isEmpty() || keys.isEmpty()) {
			LOG.warn("Online Watch: settings incomplete, nothing will be sent");
			return;
		}
		// LOGIN fires once per connection to a server; a Hypixel internal server switch stays on the
		// same connection, so it does not fire again
		ClientConnectionEvents.LOGIN.register(ctx -> onConnect(ctx.minecraft(), ctx.serverAddress()));
		// the leave code as early as possible: leaving the server, the game closing, or Java
		// shutting down (whichever comes first, the others then find nothing left to send)
		ClientConnectionEvents.DISCONNECT.register(ctx -> onLeave());
		MinecraftClientEvents.STOP.register(mc -> onLeave());
		// the game closing: send the leave code before Java shuts down
		Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
			public void run() { onLeave(); }
		}, "onlinewatch-leave"));
		LOG.info("Online Watch ready for {} account(s)", keys.size());
	}

	private void onConnect(Minecraft mc, String connected) {
		if (mc == null) {
			mc = Minecraft.getInstance();
		}
		// the address as typed in the server list or direct connect (e.g. mc.hypixel.net); OSL's own
		// address comes from the network connection and is often only the resolved IP
		ServerListEntry server = mc.getCurrentServerEntry();
		String address = server != null && server.ip != null ? server.ip : connected;
		if (address == null || !address.toLowerCase(Locale.ROOT).contains("hypixel.net")) {
			LOG.info("Online Watch: {} is not Hypixel, nothing sent", address);
			return;
		}
		Session session = mc.getSession();
		String name = session.getUsername();
		if (name == null || !keys.containsKey(name.toLowerCase(Locale.ROOT))) {
			if (name != null) {
				LOG.info("Online Watch: {} is not one of the watched accounts, nothing sent", name);
			}
			return;
		}
		UUID uuid = session.getProfile().getId();
		if (uuid == null) {
			return; // offline profile with no UUID: cannot join Hypixel anyway
		}
		final String who = name;
		final JsonObject entry = new JsonObject();
		synchronized (this) {
			current = name;
			currentId = uuid.toString().replace("-", "");
			joinCode = code(name, currentId, null);
			entry.add("join", new JsonParser().parse(joinCode));
		}
		// in the background: joining never waits for Discord
		new Thread(new Runnable() {
			public void run() {
				for (int tries = 3; tries > 0; tries--) {
					String failed = write(who, entry, 15000);
					if (failed == null) {
						LOG.info("Online Watch: join code sent");
						return;
					}
					LOG.warn("Online Watch: sending the join code failed ({}){}", failed,
							tries > 1 ? ", trying again" : "");
					sleep(5000);
				}
			}
		}, "onlinewatch-join").start();
	}

	private void onLeave() {
		final String name;
		final JsonObject entry = new JsonObject();
		synchronized (this) { // once per session, whichever hook comes first
			name = current;
			if (name == null) {
				return; // not on Hypixel with a watched account, or already sent
			}
			current = null;
			entry.add("join", new JsonParser().parse(joinCode));
			entry.add("leave", new JsonParser().parse(code(name, currentId, "leave")));
		}
		// right away and waiting for it (at most a few seconds): when the game is being closed, a
		// request in the background would die with it
		String failed = write(name, entry, 4000);
		if (failed == null) {
			LOG.info("Online Watch: leave code sent");
			return;
		}
		LOG.warn("Online Watch: leave code not sent ({}), trying again in the background", failed);
		// the game is still running (left the server, not closed): two more tries
		new Thread(new Runnable() {
			public void run() {
				for (int tries = 2; tries > 0; tries--) {
					sleep(5000);
					String again = write(name, entry, 15000);
					if (again == null) {
						LOG.info("Online Watch: leave code sent");
						return;
					}
					LOG.warn("Online Watch: sending the leave code failed ({})", again);
				}
			}
		}, "onlinewatch-leave-retry").start();
	}

	/**
	 * Puts the account's entry into the shared message: reads the message, changes only this
	 * account's entry, writes it back. Returns null when done, else why not (Discord's answer).
	 */
	private String write(String name, JsonObject entry, int timeoutMs) {
		String url = webhook + "/messages/" + message;
		try {
			String[] got = http(url, "GET", null, timeoutMs);
			if (got[0].charAt(0) != '2') {
				return why(got);
			}
			JsonObject all = new JsonObject();
			try {
				String content = new JsonParser().parse(got[1]).getAsJsonObject().get("content").getAsString();
				JsonElement parsed = new JsonParser().parse(content);
				if (parsed.isJsonObject()) {
					all = parsed.getAsJsonObject();
				}
			} catch (Exception e) {
				// empty or not JSON yet: start with this account only
			}
			all.add(name.toLowerCase(Locale.ROOT), entry);
			JsonObject body = new JsonObject();
			body.addProperty("content", all.toString());
			String[] put = http(url, "PATCH", body.toString(), timeoutMs);
			return put[0].charAt(0) == '2' ? null : why(put);
		} catch (Exception e) {
			return e.toString();
		}
	}

	/** One HTTP request. Returns {status code as text, body}. */
	private String[] http(String url, String method, String body, int timeoutMs) throws Exception {
		try {
			Class.forName("java.net.http.HttpClient");
		} catch (ClassNotFoundException e) {
			return httpOld(url, method, body, timeoutMs); // Java 8
		}
		return httpNew(url, method, body, timeoutMs);
	}

	/**
	 * Java 11 and newer (OneClient, most launchers): java.net.http, which knows PATCH. Called by
	 * reflection, because the jar is built for Java 8. HttpURLConnection cannot send PATCH there:
	 * the trick that forces it on Java 8 is blocked by the module system.
	 */
	private static String[] httpNew(String url, String method, String body, int timeoutMs) throws Exception {
		Class<?> clientClass = Class.forName("java.net.http.HttpClient");
		Class<?> requestClass = Class.forName("java.net.http.HttpRequest");
		Class<?> builderClass = Class.forName("java.net.http.HttpRequest$Builder");
		Class<?> publisherClass = Class.forName("java.net.http.HttpRequest$BodyPublisher");
		Class<?> publishersClass = Class.forName("java.net.http.HttpRequest$BodyPublishers");
		Class<?> handlerClass = Class.forName("java.net.http.HttpResponse$BodyHandler");
		Class<?> handlersClass = Class.forName("java.net.http.HttpResponse$BodyHandlers");
		Class<?> responseClass = Class.forName("java.net.http.HttpResponse");

		Object builder = requestClass.getMethod("newBuilder", java.net.URI.class).invoke(null, java.net.URI.create(url));
		builderClass.getMethod("timeout", java.time.Duration.class).invoke(builder, java.time.Duration.ofMillis(timeoutMs));
		builderClass.getMethod("header", String.class, String.class).invoke(builder, "User-Agent", "online-watch-mod/1.3-fabric");
		Object publisher;
		if (body != null) {
			builderClass.getMethod("header", String.class, String.class).invoke(builder, "Content-Type", "application/json");
			publisher = publishersClass.getMethod("ofString", String.class).invoke(null, body);
		} else {
			publisher = publishersClass.getMethod("noBody").invoke(null);
		}
		builderClass.getMethod("method", String.class, publisherClass).invoke(builder, method, publisher);
		Object request = builderClass.getMethod("build").invoke(builder);
		Object client = CLIENT[0];
		if (client == null) {
			Object cb = clientClass.getMethod("newBuilder").invoke(null);
			Class<?> cbClass = Class.forName("java.net.http.HttpClient$Builder");
			cbClass.getMethod("connectTimeout", java.time.Duration.class).invoke(cb, java.time.Duration.ofMillis(timeoutMs));
			client = cbClass.getMethod("build").invoke(cb);
			CLIENT[0] = client;
		}
		Object handler = handlersClass.getMethod("ofString").invoke(null);
		Object response;
		try {
			response = clientClass.getMethod("send", requestClass, handlerClass).invoke(client, request, handler);
		} catch (java.lang.reflect.InvocationTargetException e) {
			throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
		}
		int status = (Integer) responseClass.getMethod("statusCode").invoke(response);
		Object text = responseClass.getMethod("body").invoke(response);
		return new String[] { Integer.toString(status), text == null ? "" : text.toString() };
	}

	private static final Object[] CLIENT = new Object[1];

	/** Java 8: HttpURLConnection, with PATCH forced in. */
	private static String[] httpOld(String url, String method, String body, int timeoutMs) throws Exception {
		HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
		c.setConnectTimeout(timeoutMs);
		c.setReadTimeout(timeoutMs);
		c.setRequestProperty("User-Agent", "online-watch-mod/1.3-fabric");
		// Discord allows PATCH; HttpURLConnection only knows a fixed set, so set it via reflection
		setMethod(c, method);
		if (body != null) {
			c.setDoOutput(true);
			c.setRequestProperty("Content-Type", "application/json");
			byte[] out = body.getBytes(UTF8);
			OutputStream os = c.getOutputStream();
			try {
				os.write(out);
			} finally {
				os.close();
			}
		}
		int status = c.getResponseCode();
		InputStream is = status / 100 == 2 ? c.getInputStream() : c.getErrorStream();
		String text = is == null ? "" : read(is);
		c.disconnect();
		return new String[] { Integer.toString(status), text };
	}

	private static void setMethod(HttpURLConnection c, String method) throws Exception {
		try {
			c.setRequestMethod(method);
		} catch (java.net.ProtocolException e) {
			// PATCH is not in HttpURLConnection's list: force the field
			java.lang.reflect.Field m = HttpURLConnection.class.getDeclaredField("method");
			m.setAccessible(true);
			m.set(c, method);
		}
	}

	private static String read(InputStream is) throws Exception {
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		byte[] buf = new byte[4096];
		int n;
		while ((n = is.read(buf)) != -1) {
			bos.write(buf, 0, n);
		}
		is.close();
		return new String(bos.toByteArray(), UTF8);
	}

	/** Status and Discord's own reason (e.g. "Unknown Message"), plus which message was meant. */
	private String why(String[] res) {
		String reason = res[1] == null ? "" : res[1].replaceAll("\\s+", " ");
		if (reason.length() > 200) {
			reason = reason.substring(0, 200);
		}
		return res[0] + " " + reason + " - message " + message;
	}

	/** A signed code: name, uuid, time, a random nonce and (for a leave) the event. */
	private String code(String name, String id, String event) {
		long time = System.currentTimeMillis();
		byte[] nonce = new byte[12];
		RANDOM.nextBytes(nonce);
		String n = hex(nonce);
		String text = name + "|" + id + "|" + time + "|" + n + (event == null ? "" : "|" + event);
		String sig = sign(keys.get(name.toLowerCase(Locale.ROOT)), text);
		return "{\"p\":\"" + name + "\",\"u\":\"" + id + "\",\"t\":" + time + ",\"n\":\"" + n + "\""
				+ (event == null ? "" : ",\"e\":\"" + event + "\"") + ",\"sig\":\"" + sig + "\"}";
	}

	private static String sign(byte[] key, String text) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(key, "HmacSHA256"));
			return hex(mac.doFinal(text.getBytes(UTF8)));
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static String hex(byte[] bytes) {
		char[] out = new char[bytes.length * 2];
		for (int i = 0; i < bytes.length; i++) {
			int v = bytes[i] & 0xFF;
			out[i * 2] = HEX[v >>> 4];
			out[i * 2 + 1] = HEX[v & 0x0F];
		}
		return new String(out);
	}

	private static byte[] unhex(String s) {
		int len = s.length();
		byte[] out = new byte[len / 2];
		for (int i = 0; i < out.length; i++) {
			out[i] = (byte) ((Character.digit(s.charAt(i * 2), 16) << 4)
					+ Character.digit(s.charAt(i * 2 + 1), 16));
		}
		return out;
	}

	private static void sleep(long ms) {
		try {
			Thread.sleep(ms);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
