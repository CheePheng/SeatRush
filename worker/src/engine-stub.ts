// The one way to reach the engine (D2, D35): every request goes to the Durable Object named by one
// constant, through this one function, which also gives the location hint. Under the `durable_object`
// scheduling policy there is no `max_instances` and no spend limit for Containers, so this fixed name is
// the only cap on how many containers run. The name never comes from request input: the function takes
// none, and a test checks that no other file calls `idFromName`, `idFromString`, `newUniqueId` or the
// namespace's `get`.
//
// The location hint is a constant here, not a config value: only the first `get()` of an object honours
// it, and an object never moves, so changing it after the object exists would do nothing (D35). The
// owner confirms the region before the first deploy (M9); a change then means a new name as well.

import type { EngineHost } from "./engine-host";

export const ENGINE_NAME = "engine";

export const LOCATION_HINT: DurableObjectLocationHint = "apac";

export interface EngineBinding {
  ENGINE: DurableObjectNamespace<EngineHost>;
}

export function engineStub(env: EngineBinding): DurableObjectStub<EngineHost> {
  return env.ENGINE.get(env.ENGINE.idFromName(ENGINE_NAME), { locationHint: LOCATION_HINT });
}
