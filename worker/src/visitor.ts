// Who a visitor is, for limits only (D25, Section 11, Privacy): a daily-salted hash of their IP address,
// an IPv6 address by its /64, since an IPv6 client controls a whole /64. The raw address is used here,
// in the Worker, and nowhere else: it is never stored, logged or forwarded.

/** The part of an address that names one visitor: an IPv4 address, or an IPv6 address's /64. */
export function ipKey(address: string | null): string {
  if (!address) return "unknown";
  const text = address.trim();
  const v4 = parseIPv4(text);
  if (v4) return v4.join(".");
  const v6 = parseIPv6(text);
  if (!v6) return "unknown";
  // An IPv4 address written as IPv6 (::ffff:a.b.c.d) is that IPv4 address.
  if (v6.slice(0, 5).every((part) => part === 0) && v6[5] === 0xffff) {
    const high = v6[6] ?? 0;
    const low = v6[7] ?? 0;
    return [high >> 8, high & 0xff, low >> 8, low & 0xff].join(".");
  }
  return `${v6.slice(0, 4).map((part) => part.toString(16)).join(":")}::/64`;
}

function parseIPv4(text: string): number[] | null {
  const parts = text.split(".");
  if (parts.length !== 4) return null;
  const octets: number[] = [];
  for (const part of parts) {
    if (!/^\d{1,3}$/.test(part)) return null;
    const value = Number(part);
    if (value > 255) return null;
    octets.push(value);
  }
  return octets;
}

/** The eight 16-bit groups of an IPv6 address, or null if it is not one. */
export function parseIPv6(input: string): number[] | null {
  let text = input;
  const zone = text.indexOf("%");
  if (zone >= 0) text = text.slice(0, zone);
  if (text.startsWith("[") && text.endsWith("]")) text = text.slice(1, -1);
  if (!text.includes(":")) return null;

  // A trailing dotted IPv4 address stands for the last two groups ("::ffff:192.0.2.1").
  let tail: number[] = [];
  const lastColon = text.lastIndexOf(":");
  const last = text.slice(lastColon + 1);
  if (last.includes(".")) {
    const v4 = parseIPv4(last);
    if (!v4) return null;
    tail = [((v4[0] ?? 0) << 8) | (v4[1] ?? 0), ((v4[2] ?? 0) << 8) | (v4[3] ?? 0)];
    // Keep a "::" that ends the rest; drop a single separating colon.
    text = text.slice(0, lastColon + 1);
    if (!text.endsWith("::")) text = text.slice(0, -1);
  }

  const halves = text.split("::");
  if (halves.length > 2) return null;
  if (halves.length === 2) {
    const head = groupsOf(halves[0] ?? "");
    const rest = groupsOf(halves[1] ?? "");
    if (!head || !rest) return null;
    // "::" stands for one or more zero groups.
    const missing = 8 - head.length - rest.length - tail.length;
    if (missing < 1) return null;
    return [...head, ...new Array<number>(missing).fill(0), ...rest, ...tail];
  }
  const groups = groupsOf(text);
  if (!groups || groups.length + tail.length !== 8) return null;
  return [...groups, ...tail];
}

/** The groups of colon-separated hex, each 1 to 4 digits; "" is none. */
function groupsOf(part: string): number[] | null {
  if (part === "") return [];
  const groups: number[] = [];
  for (const group of part.split(":")) {
    if (!/^[0-9a-fA-F]{1,4}$/.test(group)) return null;
    groups.push(parseInt(group, 16));
  }
  return groups;
}

const encoder = new TextEncoder();

/** The key for the day's salt: HMAC-SHA-256 under the salt, which the Durable Object makes each day. */
export function importSalt(salt: string): Promise<CryptoKey> {
  return crypto.subtle.importKey("raw", encoder.encode(salt), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
}

/** The visitor hash (`X-Visitor`): 64 hex characters, which the engine's `[A-Za-z0-9_-]{8,128}` takes. */
export async function visitorHash(saltKey: CryptoKey, key: string): Promise<string> {
  const mac = await crypto.subtle.sign("HMAC", saltKey, encoder.encode(key));
  return [...new Uint8Array(mac)].map((byte) => byte.toString(16).padStart(2, "0")).join("");
}
