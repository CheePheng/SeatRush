package dev.seatrush.engine.show;

import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The shipped show settings with some values changed, for smaller or faster shows in tests. */
public final class TestSettings {

	private TestSettings() {
	}

	/**
	 * The shipped settings, with each {@code "group.field"} (or {@code "field"} at the top) set to its
	 * value; every other number stays as shipped, and the result is checked as the engine checks the
	 * file.
	 */
	public static ShowSettings with(Map<String, Long> changes) {
		JsonMapper json = JsonMapper.builder().build();
		ObjectNode root = (ObjectNode) json.readTree(ShowSettingsTests.shipped());
		for (Map.Entry<String, Long> change : changes.entrySet()) {
			String[] path = change.getKey().split("\\.");
			ObjectNode node = root;
			for (int i = 0; i < path.length - 1; i++) {
				JsonNode next = node.get(path[i]);
				if (!(next instanceof ObjectNode object)) {
					throw new IllegalArgumentException("No group " + path[i] + " in the show settings");
				}
				node = object;
			}
			String field = path[path.length - 1];
			if (node.get(field) == null) {
				throw new IllegalArgumentException("No setting " + change.getKey());
			}
			node.put(field, change.getValue());
		}
		return ShowSettings.parse(json.writeValueAsString(root));
	}

}
