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

// The game lives in the portfolio (the owner's call, 2026-12-11): opened on its own address, outside
// any frame, it sends the visitor to its entry there, whose viewer frames it. Other addresses (local
// runs) and ?test (the checks) are left alone.
const HOME = "seat-rush.doctorwilddoctorwild.workers.dev";
const PORTFOLIO_ENTRY = "https://portfolio.doctorwilddoctorwild.workers.dev/#/integrations/seat-rush";

if (window.top === window.self && location.hostname === HOME && !options.test) {
  location.replace(PORTFOLIO_ENTRY);
} else {
  render(<App options={options} />, document.getElementById("app")!);
}
