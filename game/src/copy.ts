// Every word the game shows, in one place (ARCHITECTURE.md Appendix A, cut to what the static game
// shows). The invented names are at the top so they can change in one place. British spelling,
// sentence case, timers as m:ss.
//
// The deck was written for a live Java server; since the demo is static (D39) the show runs in the
// browser, so lines that said "the server" now say what is true here.

export const NAMES = {
  game: "Seat Rush",
  band: "Pocket Thunder",
  hall: "Ninefold Hall",
  bank: "Pretend Bank",
};

const n = (x: number) => x.toLocaleString("en-GB");
const secs = (ms: number) => (ms / 1000).toFixed(1);

export const COPY = {
  tabTitle: `${NAMES.game}: get a seat before the bots do`,
  howItWorks: "How it works",

  first: {
    band: NAMES.band,
    where: `Tonight at ${NAMES.hall}`,
    pitch: (bots: number) => `Get a seat before ${n(bots)} bots do.`,
    join: "Join the queue",
    small: "About a minute. No sign-up.",
    hallAlt: (seats: number) => `The hall: ${n(seats)} seats in nine blocks facing the stage.`,
  },

  waiting: {
    title: "Doors open in",
    withYou: (bots: number) => `${n(bots)} bots are waiting with you.`,
    open: "Doors open!",
    number: (place: number) => `You're number ${n(place)}.`,
    fair: "Everyone already waiting got a random place, so being fast didn't help the bots.",
  },

  queue: {
    ahead: "ahead of you",
    turnIn: (s: number) => `Your turn in about ${n(Math.max(1, Math.round(s)))} second${Math.round(s) === 1 ? "" : "s"}`,
    measured: "Worked out from how fast the line is moving right now.",
    gateRate: (rate: number) => `Worked out from the gate's speed: ${rate} buyers a second.`,
    none: "Can't estimate right now: the line is waiting for seats to free up.",
    behind: (count: number) => `${n(count)} bot${count === 1 ? "" : "s"} behind you, and counting.`,
    bots: "Everyone else in line is a bot. Same rules as you.",
    skip: "Skip the wait",
    skipNote: "Fast-forwards the queue. You keep your place.",
    skipping: "Fast-forwarding…",
    next: "You're next.",
    first: "You're first in line.",
    likelySoldOut: "There may be no seats left by your turn.",
    gate: "Gate",
    dotKey: "Each dot is one buyer. Yours is red.",
  },

  turn: {
    heading: "Your turn. Pick a seat.",
    left: (count: number) => `${n(count)} seat${count === 1 ? "" : "s"} left`,
    stage: "Stage",
    block: (name: string, free: number) => `${name}, ${free} free`,
    free: "Free",
    taken: "Taken",
    yours: "Yours",
    take: (row: string, seat: number) => `Take row ${row}, seat ${seat}`,
    takeNote: "Best seat left. Or tap a block to choose.",
    noneFree: "No seat is free right now. Some may come back on sale in a moment.",
    back: "Back to the whole hall",
    fellBack: (a: string, b: string) => `A bot got ${a} first, so you got ${b}.`,
    pickedTaken: (a: string, b: string) => `A bot got ${a} first. Next best: ${b}.`,
    justTaken: "Just taken. Pick another.",
    warning: (left: string) => `Still there? Your turn ends in ${left}.`,
    moreTime: "More time",
    seatName: (row: string, seat: number, state: string) => `Row ${row}, seat ${seat}, ${state}`,
  },

  held: {
    price: "48 coins",
    heldFor: (left: string) => `Held for you: ${left}`,
    pay: "Pay 48 coins",
    pretend: `${NAMES.bank}. Pretend money.`,
    different: "Pick a different seat",
    warning: (left: string) => `Your hold ends in ${left}.`,
  },

  paying: {
    asking: `Asking ${NAMES.bank}…`,
    timedOut: "Your bank timed out.",
    noAnswer: `${NAMES.bank} didn't answer in time.`,
    stillHeld: (left: string) => `Your seat is still held: ${left}`,
    botsTried: (count: number) =>
      count === 0 ? "No bot has tried for it yet." : `${n(count)} bot${count === 1 ? " has" : "s have"} tried to take it.`,
    tryAgain: "Try again",
    staged: "You won't pay twice. We caused this timeout on purpose; what happens next follows the booking engine's rules.",
    checking: `Checking with ${NAMES.bank}…`,
    paid: "Paid.",
    once: "Charged 48 coins once, not twice.",
    byRetry:
      "Your first try did reach the bank. Its answer came back too late, so the retry found that payment instead of making a new one.",
    byRetryNew: "Your first try didn't go through, so the retry made the payment. You were charged once.",
    byCallback: `${NAMES.bank} confirmed your first try, so you didn't need to try again.`,
    byCallbackAfterRetry: `${NAMES.bank} sent word that your first try went through, so trying again just fetched your ticket.`,
    triedWhilePaying: (count: number) =>
      count === 0
        ? "No bot tried for your seat this time."
        : `${n(count)} bot${count === 1 ? "" : "s"} tried for your seat while you paid. It stayed yours.`,
    getTicket: "Get your ticket",
  },

  ticket: {
    heading: "Your ticket",
    band: NAMES.band,
    hall: NAMES.hall,
    when: (date: string) => `Tonight, ${date}. Doors 8 pm.`,
    row: "Row",
    seat: "Seat",
    admit: "Admit one",
    stamp: "Paid once",
    code: (code: string) => `Ticket ${code}`,
    bought: (time: string) => `Bought at ${time}`,
  },

  result: {
    selling: (left: number) => `Selling the last seats… ${n(left)} left.`,
    soldIn: (seats: number, s: number) => `${n(seats)} seats sold in ${n(Math.round(s))} seconds.`,
    soldInSkipped: (seats: number, s: number) =>
      `${n(seats)} seats sold in ${n(Math.round(s))} seconds, part of it fast-forwarded.`,
    soldOf: (sold: number, seats: number) => `${n(sold)} of ${n(seats)} seats sold in 3 minutes.`,
    noneTwice: "None sold twice.",
    wait: (said: number, took: number) => `Your wait: we said ${secs(said)} seconds, it took ${secs(took)}.`,
    waitSkipped: (said: number, took: number) =>
      `Your wait in queue time: we said ${secs(said)} seconds, it took ${secs(took)}.`,
    noWait: "You didn't have to wait.",
    noEstimate: "We couldn't estimate your wait.",
    refused: (k: number) => `The ticket book refused ${n(k)} second ticket${k === 1 ? "" : "s"} for a seat. That's a bug.`,
    mismatch: (k: number) => `${n(k)} seat record${k === 1 ? " doesn't" : "s don't"} match${k === 1 ? "es" : ""} its ticket. That's a bug.`,
    chargedTwice: (k: number) => `${n(k)} buyer${k === 1 ? " was" : "s were"} charged twice. That's a bug.`,
    orphanCharges: (k: number) => `${n(k)} charge${k === 1 ? " has" : "s have"} neither a ticket nor a refund. That's a bug.`,
    oddTickets: (k: number) => `${n(k)} ticket${k === 1 ? " doesn't" : "s don't"} have exactly one payment behind it. That's a bug.`,
    playAgain: "Play again",
    seeHow: "See how it works",
  },

  ends: {
    soldOut: "Sold out. Every seat went before your turn.",
    soldOutTurn: "Sold out. The last seat went while you were choosing.",
    turnLost: "Your turn ran out, so your place went to the next buyer. The bots get the same rule.",
    holdLost: "Your hold ran out, so the seat went back on sale.",
    holdLostRefunded: "Your hold ran out, so the seat went back on sale. Your payment has been refunded.",
  },

  sr: {
    doors: (place: number, s: number | null) =>
      `Doors open. You're number ${n(place)}.` + (s === null ? "" : ` Your turn in about ${n(Math.round(s))} seconds.`),
    queue: (ahead: number, s: number | null) =>
      `${n(ahead)} ahead of you.` + (s === null ? "" : ` About ${n(Math.max(1, Math.round(s)))} seconds.`),
    turn: (row: string, seat: number) => `Your turn. Suggested seat: row ${row}, seat ${seat}.`,
    held: (row: string, seat: number) => `Row ${row}, seat ${seat} is held for you for 2 minutes.`,
    paid: "Paid. Charged 48 coins once.",
    ticket: (row: string, seat: number) =>
      `Your ticket: ${NAMES.band} at ${NAMES.hall}, tonight. Row ${row}, seat ${seat}. Paid once.`,
    newTab: "(opens in a new tab)",
  },

  titles: {
    first: `${NAMES.game}: get a seat before the bots do`,
    waiting: `Waiting for the doors – ${NAMES.game}`,
    queued: `In the queue – ${NAMES.game}`,
    turn: `Your turn – ${NAMES.game}`,
    held: `Seat held – ${NAMES.game}`,
    paying: `Paying – ${NAMES.game}`,
    timedOut: `Bank timed out – ${NAMES.game}`,
    paid: `Paid – ${NAMES.game}`,
    ticket: `Your ticket – ${NAMES.game}`,
    over: `Show over – ${NAMES.game}`,
  },

  panel: {
    title: "How Seat Rush works",
    close: "Close",
    hereTitle: "This show runs in your browser",
    here: (seats: number, bots: number, rate: number) =>
      `The queue, the ${n(bots)} bots, the ${n(seats)} seats and ${NAMES.bank} you play with are a small model of the booking engine's rules, running in this page with the engine's own settings (${rate} buyers a second through the gate, 2 minutes to pick and to pay). Nothing you do is sent anywhere.`,
    engineTitle: "The engine behind the rules",
    engine:
      "The booking engine is Java 25 and Spring Boot, with PostgreSQL 18, compiled ahead of time with GraalVM. It isn't running behind this page. On GitHub, every change runs its tests, builds the engine into a container and plays a whole show in it, with 3,000 bots and a real database.",
    ciTitle: "Its latest show on GitHub",
    ciNumbers: (sold: number, seats: number, s: number, fastForwarded: boolean) =>
      `${n(sold)} of ${n(seats)} seats sold in ${n(Math.round(s))} seconds${fastForwarded ? ", part of it fast-forwarded" : ""}.`,
    ciTwice: (refused: number, mismatches: number) =>
      refused === 0 && mismatches === 0
        ? "No seat sold twice: the database never had to refuse a second ticket, and every sold seat matched its ticket."
        : `Second tickets refused: ${n(refused)}. Seats that disagree with their ticket: ${n(mismatches)}.`,
    ciCharged: (twice: number, retried: number) =>
      twice === 0
        ? `Nobody charged twice, with ${n(retried)} payments retried after a bank timeout.`
        : `Buyers charged twice: ${n(twice)}, with ${n(retried)} payments retried.`,
    ciWhen: (date: string, commit: string) => `Played on ${date}, on commit ${commit}.`,
    ciLink: "See that run on GitHub",
    ciMissing: "No result from GitHub has been added to this page yet.",
    promisesTitle: "What the rules promise",
    promises: [
      ["A fair queue.", "Everyone in the waiting room gets a random place when the doors open; after that it's first come, first served. The gate lets 12 buyers a second pick a seat, and only while there are more free seats than buyers choosing."],
      ["An honest wait time.", "Your place divided by how many buyers left the queue in the last 10 seconds. Your first estimate is kept and compared with your real wait on your ticket."],
      ["Your seat is held while you pay.", "Once you take a seat, nobody else can have it for 2 minutes. Bots that try for it are turned away and counted."],
      ["You're charged once.", `Your payment gets a key when you first press Pay. Trying again sends the same key, and ${NAMES.bank} returns the first payment instead of charging again.`],
      ["No seat is sold twice.", "A seat goes from free to held to sold in one step that checks its current state, and the ticket book refuses a second ticket for a seat. After the show, every sold seat is checked against its ticket."],
    ] as const,
    stagedTitle: "Staged on purpose",
    staged: [
      `Your first payment always times out. ${NAMES.bank} takes the money, then holds back its answer until the booking system has stopped waiting. The retry and the single charge are the rules at work.`,
      "The bots follow the same rules as you. Each one thinks for 1 to 4 seconds, prefers seats near the stage, and 8 in 100 have a payment time out and retry.",
      "Bots see the seat map about a second late, as a real app would, so they sometimes go for seats already taken. If your suggested seat goes first, you get the next best.",
    ],
    seed: (seed: number) => `This show's seed is ${seed}. It fixes the bots' plans.`,
    codeTitle: "Read the code",
    code: "The whole project on GitHub",
    footer: `An independent, open-source project. The band, the hall, the bank and the bots are made up. No real money changes hands.`,
  },

  noScript: `${NAMES.game} needs JavaScript to run.`,
};
