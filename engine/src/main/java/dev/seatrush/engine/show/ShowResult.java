package dev.seatrush.engine.show;

import java.util.Map;

/**
 * A show's end-of-show result (ARCHITECTURE.md 6.6, Section 5's {@code result}), as stored in
 * {@code show_results}.
 * @param fields the result, in the order of Section 5
 * @param json the same, as JSON
 */
public record ShowResult(Map<String, Object> fields, String json) {

	/** A count of the result, such as {@code sold} or {@code chargedTwice}. */
	public long count(String name) {
		Object value = this.fields.get(name);
		if (!(value instanceof Number number)) {
			throw new IllegalArgumentException("The result has no count " + name + ": " + value);
		}
		return number.longValue();
	}

}
