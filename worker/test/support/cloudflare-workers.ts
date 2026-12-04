// Stands in for the Workers runtime's `cloudflare:workers` module in Node (vitest.config.ts): the base
// class keeps `ctx` and `env`, as the runtime's does. Nothing else of the module is used by the Worker.

export class DurableObject<Env = unknown> {
  protected ctx: DurableObjectState;
  protected env: Env;

  constructor(ctx: DurableObjectState, env: Env) {
    this.ctx = ctx;
    this.env = env;
  }
}
