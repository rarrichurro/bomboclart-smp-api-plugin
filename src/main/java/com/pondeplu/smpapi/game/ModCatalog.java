package com.pondeplu.smpapi.game;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ContactInformation;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.fabricmc.loader.api.metadata.Person;

import com.pondeplu.smpapi.ApiBackend;
import com.pondeplu.smpapi.SmpApiMod;

/**
 * The installed-mod list, with each mod's own icon.
 *
 * <p>The website already builds a mod list by scraping Modrinth URLs out of {@code compose.yaml};
 * this reports what the server actually loaded instead, so a mod added by hand, pinned to a
 * different build, or failing to load can never silently disagree with the page.
 *
 * <p>The mod list cannot change while the server runs, so it is built once and cached; icons are
 * read from the jars on first request and kept.
 */
public final class ModCatalog {
	/** Anything bigger than this is not a mod icon, and we are not going to serve it. */
	private static final int MAX_ICON_BYTES = 2 * 1024 * 1024;

	/** Requested icon size; Fabric picks the closest one a mod actually ships. */
	private static final int ICON_SIZE = 128;

	private final Map<String, JsonArray> listCache = new ConcurrentHashMap<>();
	private final Map<String, ApiBackend.ModIcon> iconCache = new ConcurrentHashMap<>();

	public JsonArray mods(boolean includeNested, boolean includeBuiltin) {
		String key = includeNested + ":" + includeBuiltin;
		return listCache.computeIfAbsent(key, ignored -> build(includeNested, includeBuiltin)).deepCopy();
	}

	private JsonArray build(boolean includeNested, boolean includeBuiltin) {
		List<ModContainer> containers = new ArrayList<>(FabricLoader.getInstance().getAllMods());

		containers.sort(Comparator.comparing(
				container -> container.getMetadata().getName().toLowerCase(Locale.ROOT)));

		JsonArray out = new JsonArray();

		for (ModContainer container : containers) {
			ModMetadata metadata = container.getMetadata();
			boolean nested = container.getContainingMod().isPresent();
			boolean builtin = "builtin".equals(metadata.getType());

			if (nested && !includeNested) {
				continue;
			}

			if (builtin && !includeBuiltin) {
				continue;
			}

			out.add(describe(container, metadata, nested));
		}

		return out;
	}

	private JsonObject describe(ModContainer container, ModMetadata metadata, boolean nested) {
		JsonObject mod = new JsonObject();
		mod.addProperty("id", metadata.getId());
		mod.addProperty("name", metadata.getName());
		mod.addProperty("version", metadata.getVersion().getFriendlyString());
		mod.addProperty("description", metadata.getDescription());
		mod.addProperty("type", metadata.getType());
		mod.addProperty("environment", metadata.getEnvironment().name().toLowerCase(Locale.ROOT));
		mod.addProperty("nested", nested);

		// The jar's filename. Lets a site join this list against wherever it got the mods from —
		// a MODS URL list in compose.yaml, for instance — on an exact key instead of guessing from
		// the mod id, which rarely matches the filename (LuckPerms-Fabric-5.5.21.jar -> luckperms).
		fileName(container).ifPresent(name -> mod.addProperty("file", name));

		container.getContainingMod().ifPresent(parent ->
				mod.addProperty("parent", parent.getMetadata().getId()));

		JsonArray authors = new JsonArray();

		for (Person person : metadata.getAuthors()) {
			authors.add(person.getName());
		}

		mod.add("authors", authors);

		JsonArray license = new JsonArray();

		for (String entry : metadata.getLicense()) {
			license.add(entry);
		}

		mod.add("license", license);

		ContactInformation contact = metadata.getContact();
		JsonObject links = new JsonObject();

		for (Map.Entry<String, String> entry : contact.asMap().entrySet()) {
			links.addProperty(entry.getKey(), entry.getValue());
		}

		mod.add("contact", links);

		// A relative path: the website is expected to proxy it, so the token stays server-side.
		boolean hasIcon = metadata.getIconPath(ICON_SIZE).isPresent();
		mod.addProperty("hasIcon", hasIcon);

		if (hasIcon) {
			mod.addProperty("icon", "/v1/mods/" + metadata.getId() + "/icon");
		}

		return mod;
	}

	/** The mod jar's filename, when it came from one. Nested mods report their own jar name. */
	private static Optional<String> fileName(ModContainer container) {
		List<Path> paths = container.getOrigin().getKind() == ModOrigin.Kind.PATH
				? container.getOrigin().getPaths()
				: List.of();

		if (paths.isEmpty()) {
			return Optional.empty();
		}

		Path file = paths.get(0).getFileName();
		return file == null ? Optional.empty() : Optional.of(file.toString());
	}

	/** Reads (and caches) a mod's icon. Returns {@code null} when the mod has none. */
	public ApiBackend.ModIcon icon(String modId) {
		if (modId == null || modId.isBlank()) {
			return null;
		}

		ApiBackend.ModIcon cached = iconCache.get(modId);

		if (cached != null) {
			return cached;
		}

		Optional<ModContainer> container = FabricLoader.getInstance().getModContainer(modId);

		if (container.isEmpty()) {
			return null;
		}

		Optional<String> iconPath = container.get().getMetadata().getIconPath(ICON_SIZE);

		if (iconPath.isEmpty()) {
			return null;
		}

		Optional<Path> file = container.get().findPath(iconPath.get());

		if (file.isEmpty() || !Files.isRegularFile(file.get())) {
			return null;
		}

		try {
			if (Files.size(file.get()) > MAX_ICON_BYTES) {
				SmpApiMod.LOGGER.warn("[smpapi] Icon for {} is larger than {} bytes, skipping",
						modId, MAX_ICON_BYTES);
				return null;
			}

			byte[] bytes = Files.readAllBytes(file.get());
			ApiBackend.ModIcon icon = new ApiBackend.ModIcon(bytes, contentType(iconPath.get()));
			iconCache.put(modId, icon);
			return icon;
		} catch (IOException e) {
			SmpApiMod.LOGGER.warn("[smpapi] Could not read the icon for {}", modId, e);
			return null;
		}
	}

	private static String contentType(String path) {
		String lower = path.toLowerCase(Locale.ROOT);

		if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
			return "image/jpeg";
		}

		if (lower.endsWith(".gif")) {
			return "image/gif";
		}

		if (lower.endsWith(".svg")) {
			return "image/svg+xml";
		}

		if (lower.endsWith(".webp")) {
			return "image/webp";
		}

		return "image/png";
	}
}
