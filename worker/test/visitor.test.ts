// D25, Section 11: a visitor is a daily-salted hash of their IP address, an IPv6 address by its /64.

import { describe, expect, it } from "vitest";
import { importSalt, ipKey, parseIPv6, visitorHash } from "../src/visitor";

describe("the address key", () => {
  it("keeps an IPv4 address as it is", () => {
    expect(ipKey("203.0.113.7")).toBe("203.0.113.7");
    expect(ipKey(" 198.51.100.200 ")).toBe("198.51.100.200");
  });

  it("keys an IPv6 address by its /64, however it is written", () => {
    const sameNetwork = [
      "2001:db8:abcd:12::1",
      "2001:0db8:abcd:0012:0000:0000:0000:0001",
      "2001:DB8:ABCD:12:ffff:ffff:ffff:ffff",
      "2001:db8:abcd:12:1:2:3:4",
      "2001:db8:abcd:12::",
      "[2001:db8:abcd:12::99]",
      "2001:db8:abcd:12::1%eth0",
      "2001:db8:abcd:12:0:0:192.0.2.1",
    ];
    for (const address of sameNetwork) expect(ipKey(address), address).toBe("2001:db8:abcd:12::/64");
  });

  it("tells /64s apart, even when only the fourth group differs", () => {
    expect(ipKey("2001:db8:abcd:13::1")).toBe("2001:db8:abcd:13::/64");
    expect(ipKey("2001:db8:abcd:13::1")).not.toBe(ipKey("2001:db8:abcd:12::1"));
    expect(ipKey("2001:db8::1")).toBe("2001:db8:0:0::/64");
    expect(ipKey("::1")).toBe("0:0:0:0::/64");
  });

  it("reads an IPv4 address written as IPv6 as that IPv4 address", () => {
    expect(ipKey("::ffff:203.0.113.7")).toBe("203.0.113.7");
    expect(ipKey("::ffff:cb00:7107")).toBe("203.0.113.7");
  });

  it("puts what is not an address under one key", () => {
    for (const bad of [null, "", "not an address", "1.2.3", "256.1.1.1", "1:2:3:4:5:6:7:8:9", "1::2::3", "12345::",
      ":1:2:3:4:5:6:7", "1:2:3:4:5:6:7:", "1::2:3:4:5:6:7:8"]) {
      expect(ipKey(bad), String(bad)).toBe("unknown");
    }
  });

  it("parses each form of IPv6 into eight groups", () => {
    expect(parseIPv6("::")).toEqual([0, 0, 0, 0, 0, 0, 0, 0]);
    expect(parseIPv6("::1")).toEqual([0, 0, 0, 0, 0, 0, 0, 1]);
    expect(parseIPv6("1::")).toEqual([1, 0, 0, 0, 0, 0, 0, 0]);
    expect(parseIPv6("::1.2.3.4")).toEqual([0, 0, 0, 0, 0, 0, 0x0102, 0x0304]);
    expect(parseIPv6("1:2:3:4:5:6:1.2.3.4")).toEqual([1, 2, 3, 4, 5, 6, 0x0102, 0x0304]);
    expect(parseIPv6("1:2:3:4:5:6:7:8")).toEqual([1, 2, 3, 4, 5, 6, 7, 8]);
  });
});

describe("the visitor hash", () => {
  it("is 64 hex characters, which the engine's X-Visitor pattern takes", async () => {
    const hash = await visitorHash(await importSalt("salt-1"), "203.0.113.7");
    expect(hash).toMatch(/^[0-9a-f]{64}$/);
    expect(hash).toMatch(/^[A-Za-z0-9_-]{8,128}$/);
  });

  it("is the same for one /64 and the same day's salt, and differs across salts and networks", async () => {
    const today = await importSalt("today");
    const tomorrow = await importSalt("tomorrow");
    const a = await visitorHash(today, ipKey("2001:db8:abcd:12::1"));
    expect(await visitorHash(today, ipKey("2001:db8:abcd:12:ffff::2"))).toBe(a);
    expect(await visitorHash(today, ipKey("2001:db8:abcd:13::1"))).not.toBe(a);
    expect(await visitorHash(tomorrow, ipKey("2001:db8:abcd:12::1"))).not.toBe(a);
  });

  it("does not contain the address", async () => {
    const hash = await visitorHash(await importSalt("s"), "203.0.113.7");
    expect(hash).not.toContain("203");
  });
});
