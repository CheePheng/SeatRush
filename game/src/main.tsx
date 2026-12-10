import { render } from "preact";
import { App } from "./ui/App";
import "./styles.css";

// ?seed=<n> fixes the bots' plans (for checks and screenshots); ?test exposes window.seatRush, the
// hooks the browser checks use to reach the end screens.
const params = new URLSearchParams(location.search);
const seed = params.get("seed");
const options = {
  seed: seed !== null && /^\d{1,9}$/.test(seed) ? Number(seed) : undefined,
  test: params.has("test"),
};

render(<App options={options} />, document.getElementById("app")!);
