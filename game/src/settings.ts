// The show's numbers, from the same file the Java engine reads (shared/show-settings.json), so the
// browser's model and the engine use one set of rules and timings.
import raw from "../../shared/show-settings.json";

export type Settings = typeof raw;

export const SETTINGS: Settings = raw;
