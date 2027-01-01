// ============================================================================
// ShakeTrack: Family Expense Tracker — Google Sheets backend
// ----------------------------------------------------------------------------
// Auth: family members sign in with Google in the app. The app sends the Google
// ID token once ("login"); we verify it with Google, check the email is on the
// family list (Lists!D), and hand back a session token used for every later call.
// The admin is whoever owns this Apps Script project (the account it runs as).
// ============================================================================

// OAuth "Web application" client ID from Google Cloud (same project as the
// Android client). Not a secret. Must match google_web_client_id in the app.
const WEB_CLIENT_ID = "658489307438-q4madllvqdr3qria2rp5hm0gb1ve1259.apps.googleusercontent.com";

// The spreadsheet this backend writes to (works whether or not the script is bound to it).
const SHEET_ID = "1xPl_2t9DiJsruaWz-eyDnZmF8Xvqwm0Ot8eJjImuBg4";
function book() {
  return SpreadsheetApp.getActive() || SpreadsheetApp.openById(SHEET_ID);
}

const N = 5000; // Maximum data rows evaluated by the sheet dashboards
const RECENT_LIMIT = 30;
const LISTS_VERSION = "3"; // bump to rewrite the Lists tab with the defaults below

// ----------------------------------------------------------------------------
// Categories (defaults written to the Lists tab; edit them there afterwards)
// ----------------------------------------------------------------------------
const EXPENSE_CATEGORIES = ["Food", "Fuel", "Transport", "Tea & snacks", "Miscellaneous", "Things bought"];
const INCOME_CATEGORIES = ["Income", "Passive income", "Borrowed"];
const SAVINGS_CATEGORIES = ["Gold", "Mutual funds / Investments", "Bank / Cash savings"];
const FIXED_CATEGORIES = [
  "Rent – Bangalore", "Rent V&B", "Grocery", "Electricity (EB) bill", "Gas",
  "Medicine", "Maid salary", "Mobile recharge", "Loan repaid"
];
// Credit cards: payment options under "Card", and the card-bill tags under Fixed expenses
const CARDS = ["ICICI card", "Jupiter card", "OneCard", "Amazon Pay Later"];
const PAYMENT_METHODS = ["GPay", "Cash", "Card"];

// Tags with special meaning
const INCOME_TAG = "Income";     // the note says what it is: salary, bonus...
const OLD_INCOME_TAG = "Salary"; // what that tag used to be
const BORROW_TAG = "Borrowed";   // money in, but it's debt, not income
const REPAY_TAG = "Loan repaid"; // money out, but it pays back debt, not spending
const SENT_TAG = "Sent to family"; // moved to another family member: one row, not spending

// Money borrowed from here on is money that person has, so it adds to what's left, and repaying takes
// it off. Loans from before this are only debt. setup() copies it to Lists!I5, where it can be changed.
const BORROW_COUNTS_FROM = "2026-12-28T21:25:00+05:30";
const BORROW_FROM_CELL = "I5";

// Lists tab columns
const L = { EXP: "A", INC: "B", PAY: "C", EMAILS: "D", CARDS: "E", SAV: "F", FIXED: "G" };

/*
 * Entry types (Expenses!B):
 *   Income     income, passive income          -> counts as income
 *   Borrowed   the "Borrowed" tag               -> debt (adds to "you owe") and money in hand, not income
 *   Expense    everyday spending                -> spending
 *   Fixed      rent, bills, maid, recharge...   -> spending
 *   Savings    gold, mutual funds, bank         -> saved, not spending
 *   Transfer   card bill paid (tag = card name) -> not spending: the card purchases already were
 *   Repayment  the "Loan repaid" tag            -> reduces "you owe" and what's left, not spending
 *   Sent       moved to another family member   -> the family's totals stay the same; what's left goes
 *              down for the sender and up for the receiver, whose email is the note
 *
 * What's left = what was left last month + income + borrowed - loans repaid - spending that wasn't on a card - savings - card bills paid.
 * (Borrowed and repaid count from BORROW_COUNTS_FROM on.)
 * A card purchase leaves the balance alone until its bill is paid.
 * The note on a Borrowed or Repayment entry is the person: who it came from, who it went back to.
 */
const TYPES = ["Income", "Borrowed", "Expense", "Fixed", "Savings", "Transfer", "Repayment", "Sent"];

// Expenses sheet columns (1-based)
const COL = { DATE: 1, TYPE: 2, CAT: 3, AMT: 4, PAY: 5, USER: 6, NET: 7, ID: 8, EMAIL: 9, NOTE: 10 };
const HEADERS = ["Date", "Type", "Category", "Amount", "Payment", "User", "Net Amount", "ID", "Email", "Note"];

function json(o) {
  return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON);
}

class ApiError extends Error {}

// ----------------------------------------------------------------------------
// HTTP entry points
// ----------------------------------------------------------------------------
function doGet() {
  return json({ ok: true, app: "ShakeTrack" });
}

function doPost(e) {
  try {
    const d = JSON.parse((e && e.postData && e.postData.contents) || "{}");
    if (d.action === "login") return json(login(d));

    const me = sessionUser(d.token);
    switch (d.action) {
      case "lists":         return json(lists(me));
      case "add":           return json(withLock(() => addEntry(me, d)));
      case "check":         return json({ ok: true, rev: revision() });
      case "recent":        return json(recent(me, d));
      case "update":        return json(withLock(() => updateEntry(me, d)));
      case "delete":        return json(withLock(() => deleteEntry(me, d)));
      case "delete_many":   return json(withLock(() => deleteEntries(me, d)));
      case "summary":       return json(summary(me, d));
      case "budget_set":    return json(withLock(() => setBudget(me, d)));
      case "members":       return json(listMembers(me));
      case "member_add":    return json(withLock(() => addMember(me, d)));
      case "nickname_set":  return json(withLock(() => setNickname(me, d)));
      case "member_remove": return json(withLock(() => removeMember(me, d)));
      case "logout":        PropertiesService.getScriptProperties().deleteProperty("s:" + d.token); return json({ ok: true });
      default: throw new ApiError("Unknown action");
    }
  } catch (err) {
    if (err instanceof ApiError) return json({ ok: false, error: err.message, auth: !!err.auth });
    return json({ ok: false, error: "Server error: " + err.message });
  }
}

function withLock(fn) {
  const lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try { return fn(); } finally { lock.releaseLock(); }
}

// ----------------------------------------------------------------------------
// Auth & family membership
// ----------------------------------------------------------------------------
function adminEmail() {
  return String(Session.getEffectiveUser().getEmail() || "").toLowerCase();
}

function memberEmails() {
  const l = listsSheet();
  const emails = l.getRange("D2:D").getValues()
    .map(r => String(r[0]).trim().toLowerCase())
    .filter(v => v.indexOf("@") > 0);
  const admin = adminEmail();
  if (admin && emails.indexOf(admin) < 0) emails.unshift(admin);
  return emails;
}

function authError(msg) {
  const e = new ApiError(msg);
  e.auth = true;
  return e;
}

function login(d) {
  if (!d.idToken) throw new ApiError("Missing Google token");
  const res = UrlFetchApp.fetch(
    "https://oauth2.googleapis.com/tokeninfo?id_token=" + encodeURIComponent(d.idToken),
    { muteHttpExceptions: true }
  );
  if (res.getResponseCode() !== 200) throw authError("Google sign-in could not be verified");
  const t = JSON.parse(res.getContentText());
  const issOk = t.iss === "accounts.google.com" || t.iss === "https://accounts.google.com";
  const verified = t.email_verified === true || t.email_verified === "true";
  if (t.aud !== WEB_CLIENT_ID || !issOk || !verified) throw authError("Google sign-in could not be verified");

  const email = String(t.email).toLowerCase();
  if (memberEmails().indexOf(email) < 0) {
    throw authError(email + " is not on the family list. Ask the admin to add you.");
  }
  const name = String(t.name || t.given_name || email.split("@")[0]);
  const token = Utilities.getUuid().replace(/-/g, "") + Utilities.getUuid().replace(/-/g, "");
  PropertiesService.getScriptProperties().setProperty("s:" + token, JSON.stringify({ e: email, n: name, t: Date.now() }));

  return Object.assign(lists(userInfo(email, name)), { token: token });
}

/** What the add screen needs: the tags, who is owed money and who money can be sent to. */
function lists(me) {
  const rows = readRows(expensesSheet());
  return Object.assign({ ok: true, me: me, debts: debts(rows), family: family(me, rows) }, readLists());
}

/** Everyone on the family list, by the name the family sees. */
function family(me, rows) {
  const nicks = readNicknames(), names = {};
  names[me.email] = me.name;
  rows.forEach(r => { if (r.email && r.user) names[r.email] = r.user; });
  return memberEmails().map(e => ({ key: e, short: shortName(e, names[e] || e.split("@")[0], nicks), me: e === me.email }));
}

function userInfo(email, name) {
  return { email: email, name: readNicknames()[email] || name, admin: email === adminEmail() };
}

function sessionUser(token) {
  if (!token) throw authError("Please sign in again");
  const raw = PropertiesService.getScriptProperties().getProperty("s:" + token);
  if (!raw) throw authError("Please sign in again");
  const s = JSON.parse(raw);
  if (memberEmails().indexOf(s.e) < 0) {
    PropertiesService.getScriptProperties().deleteProperty("s:" + token);
    throw authError("You were removed from the family list");
  }
  return userInfo(s.e, s.n);
}

function requireAdmin(me) {
  if (!me.admin) throw new ApiError("Only the admin can do that");
}

function listMembers(me) {
  requireAdmin(me);
  return { ok: true, admin: adminEmail(), members: memberEmails(), nicknames: readNicknames() };
}

// Nicknames tab: Email | Nickname (editable in the sheet too)
function readNicknames() {
  const sh = book().getSheetByName("Nicknames");
  const out = {};
  if (sh) sh.getRange("A2:B").getValues().forEach(r => {
    const email = String(r[0]).trim().toLowerCase(), nick = String(r[1]).trim();
    if (email && nick) out[email] = nick;
  });
  return out;
}

/** Sets what the family sees instead of someone's Google name; empty goes back to that name. */
function setNickname(me, d) {
  requireAdmin(me);
  const email = String(d.email || "").trim().toLowerCase();
  if (memberEmails().indexOf(email) < 0) throw new ApiError("That person isn't on the family list");
  // A leading = + - @ would turn the cell into a formula
  const nick = String(d.nickname || "").replace(/\s+/g, " ").replace(/^[\s=+\-@']+/, "").trim().slice(0, 24);
  const ss = book();
  let sh = ss.getSheetByName("Nicknames");
  if (!sh) {
    sh = ss.insertSheet("Nicknames");
    sh.getRange("A1:B1").setValues([["Email", "Nickname"]]).setFontWeight("bold").setBackground("#E2E8F0");
    sh.setColumnWidth(1, 240);
    sh.setColumnWidth(2, 160);
  }
  const all = readNicknames();
  if (nick) all[email] = nick; else delete all[email];
  const left = Object.keys(all).map(k => [k, all[k]]);
  sh.getRange("A2:B").clearContent();
  if (left.length) sh.getRange(2, 1, left.length, 2).setValues(left);
  return listMembers(me);
}

function addMember(me, d) {
  requireAdmin(me);
  const email = String(d.email || "").trim().toLowerCase();
  if (!/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(email)) throw new ApiError("That doesn't look like an email address");
  const l = listsSheet();
  const existing = l.getRange("D2:D").getValues().map(r => String(r[0]).trim().toLowerCase());
  if (existing.indexOf(email) < 0 && email !== adminEmail()) {
    let row = existing.findIndex(v => v === "") ;
    row = row < 0 ? existing.length + 2 : row + 2;
    l.getRange(row, 4).setValue(email);
  }
  return listMembers(me);
}

function removeMember(me, d) {
  requireAdmin(me);
  const email = String(d.email || "").trim().toLowerCase();
  if (email === adminEmail()) throw new ApiError("The admin can't be removed");
  const l = listsSheet();
  const vals = l.getRange("D2:D").getValues();
  for (let i = vals.length - 1; i >= 0; i--) {
    if (String(vals[i][0]).trim().toLowerCase() === email) l.getRange(i + 2, 4).setValue("");
  }
  // Compact the column so there are no gaps
  const left = memberEmailsRaw(l);
  l.getRange("D2:D").clearContent();
  if (left.length) l.getRange(2, 4, left.length, 1).setValues(left.map(v => [v]));
  return listMembers(me);
}

function memberEmailsRaw(l) {
  return l.getRange("D2:D").getValues().map(r => String(r[0]).trim()).filter(String);
}

// ----------------------------------------------------------------------------
// Lists (categories / payment methods)
// ----------------------------------------------------------------------------
function listsSheet() {
  const ss = book();
  return ss.getSheetByName("Lists") || setupLists();
}

function readLists() {
  const vals = listsSheet().getRange("A2:G").getValues();
  const col = c => vals.map(r => String(r[c.charCodeAt(0) - 65]).trim()).filter(String);
  const or = (v, d) => v.length ? v : d;
  const cards = or(col(L.CARDS), CARDS);
  return {
    expense_categories: or(col(L.EXP), EXPENSE_CATEGORIES),
    income_categories: or(col(L.INC), INCOME_CATEGORIES),
    savings_categories: or(col(L.SAV), SAVINGS_CATEGORIES),
    fixed_categories: or(col(L.FIXED), FIXED_CATEGORIES),
    payments: or(col(L.PAY), PAYMENT_METHODS),
    cards: cards,
    transfer_categories: cards // card-bill tags (older app versions read this name)
  };
}

// ----------------------------------------------------------------------------
// Entries
// ----------------------------------------------------------------------------
function expensesSheet() {
  const ss = book();
  let sh = ss.getSheetByName("Expenses");
  if (!sh) {
    sh = ss.insertSheet("Expenses");
  }
  if (sh.getRange(1, COL.NOTE).getValue() !== "Note") {
    sh.getRange(1, 1, 1, HEADERS.length).setValues([HEADERS]).setFontWeight("bold").setBackground("#F1F5F9");
  }
  return sh;
}

function lastDataRow(sh) {
  const colA = sh.getRange("A:A").getValues();
  let n = colA.length;
  while (n > 1 && (colA[n - 1][0] === "" || colA[n - 1][0] === null)) n--;
  return n; // 1 when only the header exists
}

/** Reads all rows, assigning IDs to legacy rows that don't have one yet. */
function readRows(sh) {
  const last = lastDataRow(sh);
  if (last < 2) return [];
  const vals = sh.getRange(2, 1, last - 1, COL.NOTE).getValues();
  let fixed = false;
  vals.forEach(v => { if (!v[COL.ID - 1]) { v[COL.ID - 1] = Utilities.getUuid(); fixed = true; } });
  if (fixed) sh.getRange(2, COL.ID, vals.length, 1).setValues(vals.map(v => [v[COL.ID - 1]]));
  return vals.map((v, i) => ({
    row: i + 2,
    date: v[COL.DATE - 1] instanceof Date ? v[COL.DATE - 1] : new Date(v[COL.DATE - 1]),
    type: TYPES.indexOf(String(v[COL.TYPE - 1])) >= 0 ? String(v[COL.TYPE - 1]) : "Expense",
    category: String(v[COL.CAT - 1]),
    amount: Math.abs(Number(v[COL.AMT - 1]) || 0),
    payment: String(v[COL.PAY - 1]),
    user: String(v[COL.USER - 1]),
    id: String(v[COL.ID - 1]),
    email: String(v[COL.EMAIL - 1]).toLowerCase(),
    note: String(v[COL.NOTE - 1] || "")
  }));
}

function toApi(r, nicks, names) {
  const o = {
    id: r.id, ts: r.date.getTime(), type: r.type, category: r.category,
    amount: r.amount, payment: r.payment, user: nicks[r.email] || r.user, short: shortName(r.email, r.user, nicks),
    email: r.email, note: r.note
  };
  if (r.type === "Sent") o.to = shortName(sentTo(r), names[sentTo(r)] || r.note.split("@")[0], nicks);
  return o;
}

/** Who a "Sent" row went to. */
function sentTo(r) {
  return r.note.trim().toLowerCase();
}

/** The nickname, or the first word of the name. */
function shortName(email, name, nicks) {
  return nicks[email] || String(name).split(" ")[0];
}

/**
 * Changes whenever the entries, lists, limits or nicknames do, including edits typed into the
 * sheet. Open apps ask for it every few seconds and reload only when it's different.
 */
function revision() {
  let h = 5381, n = 0;
  ["Expenses", "Lists", "Budgets", "Nicknames"].forEach(name => {
    const sh = book().getSheetByName(name);
    const rows = sh ? sh.getLastRow() : 0;
    const s = name + (rows ? JSON.stringify(sh.getRange(1, 1, rows, COL.NOTE).getValues()) : "");
    for (let i = 0; i < s.length; i++) h = ((h * 33) ^ s.charCodeAt(i)) >>> 0;
    n += s.length;
  });
  return h + "-" + n;
}

/** The tag decides Borrowed / Repayment / Sent; otherwise the section the app saved it from. */
function entryType(type, category) {
  const c = String(category).trim().toLowerCase();
  if (c === BORROW_TAG.toLowerCase()) return "Borrowed";
  if (c === REPAY_TAG.toLowerCase()) return "Repayment";
  if (c === SENT_TAG.toLowerCase()) return "Sent";
  return TYPES.indexOf(type) >= 0 ? type : "Expense";
}

/** What the entry does to the balance. A card purchase does nothing: paying the card's bill does. */
function netAmount(type, amount, payment, cards) {
  if (type === "Income" || type === "Borrowed") return amount;
  if (type === "Sent") return 0; // still in the family
  if ((type === "Expense" || type === "Fixed") && cards.indexOf(payment) >= 0) return 0;
  return -amount;
}

function cleanEntry(d) {
  const amount = Math.abs(Number(d.amount) || 0);
  if (!(amount > 0)) throw new ApiError("Amount must be more than 0");
  const category = String(d.category || "").trim() || "Miscellaneous";
  const type = entryType(String(d.type || ""), category);
  const payment = String(d.payment || "").trim() || "GPay";
  const note = String(d.note || "").trim().slice(0, 200);
  // From a phone that still has the old tag
  if (type === "Income" && category === OLD_INCOME_TAG && readLists().income_categories.indexOf(OLD_INCOME_TAG) < 0) {
    return { type: type, amount: amount, category: INCOME_TAG, payment: payment, note: note || OLD_INCOME_TAG };
  }
  return { type: type, amount: amount, category: category, payment: payment, note: note };
}

/** Money can only be sent to someone else in the family, and not from a credit card. */
function checkSent(e, from, before) {
  if (e.type !== "Sent") return e;
  e.category = SENT_TAG;
  e.note = e.note.toLowerCase();
  if (e.note === from) throw new ApiError("Pick someone other than the sender");
  // Someone who has since left the family stays on the entries they were already on
  if (e.note !== before && memberEmails().indexOf(e.note) < 0) throw new ApiError("That person isn't on the family list");
  if (readLists().cards.indexOf(e.payment) >= 0) e.payment = "GPay";
  return e;
}

function writeRow(sh, row, date, e, me, id) {
  sh.getRange(row, 1, 1, COL.NOTE).setValues([[
    date, e.type, e.category, e.amount, e.payment, me.name,
    netAmount(e.type, e.amount, e.payment, readLists().cards), id, me.email, e.note
  ]]);
  sh.getRange(row, COL.DATE).setNumberFormat("dd-mmm-yyyy hh:mm");
  sh.getRange(row, COL.AMT).setNumberFormat('"₹"#,##0.00');
  sh.getRange(row, COL.NET).setNumberFormat('"₹"#,##0.00');
}

function addEntry(me, d) {
  const sh = expensesSheet();
  const id = String(d.id || Utilities.getUuid());
  // Idempotent: a retried upload with the same id is not added twice
  const ids = readRows(sh).map(r => r.id);
  if (ids.indexOf(id) >= 0) return { ok: true, id: id, duplicate: true };
  const e = checkSent(cleanEntry(d), me.email);
  const date = d.ts ? new Date(Number(d.ts)) : new Date();
  writeRow(sh, Math.max(lastDataRow(sh) + 1, 2), date, e, me, id);
  const out = { ok: true, id: id };
  if (e.type === "Borrowed" || e.type === "Repayment") out.debts = debts(readRows(sh));
  return out;
}

/** What's owed to each person: borrowed, repaid and left. Names match whatever their capitals. */
function debts(rows) {
  const by = {};
  rows.forEach(r => {
    if (r.type !== "Borrowed" && r.type !== "Repayment") return;
    const key = debtKey(r.note);
    const p = by[key] = by[key] || { name: r.note.trim(), borrowed: 0, repaid: 0 };
    if (r.type === "Borrowed") p.borrowed += r.amount; else p.repaid += r.amount;
  });
  const r2 = v => Math.round(v * 100) / 100;
  return Object.keys(by).map(key => {
    const p = by[key];
    return { name: p.name, borrowed: r2(p.borrowed), repaid: r2(p.repaid), left: r2(p.borrowed - p.repaid) };
  }).sort((a, b) => b.left - a.left);
}

function debtKey(name) {
  return String(name).trim().toLowerCase().replace(/\s+/g, " ");
}

/** From when borrowed and repaid money counts in what's left. */
function borrowCountsFrom() {
  const v = listsSheet().getRange(BORROW_FROM_CELL).getValue();
  return v instanceof Date ? v : new Date(BORROW_COUNTS_FROM);
}

/** Everything still owed. Paying one person extra doesn't shrink what another is owed. */
function totalOwed(list) {
  return Math.max(0, list.reduce((sum, p) => sum + (p.name ? Math.max(0, p.left) : p.left), 0));
}

function findOwned(me, id) {
  const sh = expensesSheet();
  const r = readRows(sh).filter(x => x.id === String(id))[0];
  if (!r) throw new ApiError("Entry not found (it may have been deleted)");
  if (!me.admin && r.email !== me.email) throw new ApiError("You can only change your own entries");
  return { sh: sh, r: r };
}

function updateEntry(me, d) {
  const f = findOwned(me, d.id);
  const e = checkSent(cleanEntry(d), f.r.email, f.r.type === "Sent" ? sentTo(f.r) : "");
  // Keep the original author on the row even when the admin edits it
  const owner = { name: f.r.user, email: f.r.email };
  writeRow(f.sh, f.r.row, f.r.date, e, owner, f.r.id);
  return { ok: true };
}

function deleteEntry(me, d) {
  const f = findOwned(me, d.id);
  f.sh.deleteRow(f.r.row);
  return { ok: true };
}

/** Deletes several entries; none are deleted unless all of them may be. */
function deleteEntries(me, d) {
  const ids = (Array.isArray(d.ids) ? d.ids : []).map(String);
  const sh = expensesSheet();
  const rows = readRows(sh).filter(r => ids.indexOf(r.id) >= 0);
  if (rows.some(r => !me.admin && r.email !== me.email)) throw new ApiError("You can only delete your own entries");
  // From the bottom up, so the row numbers above stay right
  rows.sort((a, b) => b.row - a.row).forEach(r => sh.deleteRow(r.row));
  return { ok: true, deleted: rows.length };
}

/**
 * The newest entries, whole days so each day's total is right, or everything from d.since (ms) on if that's further back.
 * `more` is the date of the next older entry, 0 when there are none.
 */
function recent(me, d) {
  const rev = revision(), nicks = readNicknames(); // rev first: a change while we read shows up as a new one
  const every = readRows(expensesSheet());
  const owed = {};
  debts(every).forEach(p => owed[debtKey(p.name)] = Math.max(0, p.left));
  const names = {};
  every.forEach(r => { if (r.email && r.user) names[r.email] = r.user; });
  const rows = every
    .filter(r => me.admin || r.email === me.email || (r.type === "Sent" && sentTo(r) === me.email))
    .sort((a, b) => b.date - a.date);
  const last = rows[Math.min(rows.length, RECENT_LIMIT) - 1];
  const from = last ? Math.min(new Date(last.date.getFullYear(), last.date.getMonth(), last.date.getDate()).getTime(), Number(d.since) || Infinity) : 0;
  const shown = rows.filter(r => r.date.getTime() >= from);
  const next = rows[shown.length];
  return { ok: true, rev: rev, more: next ? next.date.getTime() : 0, entries: shown.map(r => {
    const o = toApi(r, nicks, names);
    if (r.type === "Borrowed") o.left = owed[debtKey(r.note)]; // still owed to that person
    return o;
  }) };
}

/** Month totals for the app's Home tab, plus running debt and per-card balances. */
function summary(me, d) {
  const rev = revision(), nicks = readNicknames();
  const now = new Date();
  const year = Number(d.year) || now.getFullYear();
  const month = d.month !== undefined ? Number(d.month) : now.getMonth(); // 0-11
  const start = new Date(year, month, 1), end = new Date(year, month + 1, 1);
  const prevStart = new Date(year, month - 1, 1);
  // Whose entries: the family, me, or one person (a key from `persons`)
  const who = d.scope === "me" ? me.email : d.scope === "person" ? String(d.person || "") : "";
  const lists = readLists();

  const rows = readRows(expensesSheet());
  const persons = {};
  rows.forEach(r => { const k = personKey(r); if (k) persons[k] = nicks[k] || r.user || k.split("@")[0]; });
  rows.forEach(r => { if (r.type === "Sent" && !persons[sentTo(r)]) persons[sentTo(r)] = nicks[sentTo(r)] || sentTo(r).split("@")[0]; });
  const all = rows.filter(r => !who || personKey(r) === who);
  const inMonth = r => r.date >= start && r.date < end;

  const sum = {}; TYPES.forEach(t => sum[t] = 0);
  const cats = { Income: {}, Expense: {}, Fixed: {}, Savings: {} };
  const bucket = { Income: "Income", Borrowed: "Income", Expense: "Expense", Fixed: "Fixed", Repayment: "Fixed", Savings: "Savings" };
  const people = {};
  const cards = {};
  lists.cards.forEach(c => cards[c] = { name: c, spent: 0, paid: 0, due: 0, items: [] });
  let count = 0, cardSpent = 0;
  const countsFrom = borrowCountsFrom();
  const earnings = []; // every income entry of the month
  const detail = r => ({
    name: r.note || r.category, category: r.category, amount: r.amount, ts: r.date.getTime(), payment: r.payment,
    short: shortName(personKey(r), persons[personKey(r)] || "", nicks)
  });
  let borrowedIn = 0, repaidOut = 0; // the part of borrowed and repaid that counts in what's left
  let carried = 0, hadMoney = false; // what was left when the month began, and whether any money came in before it

  all.filter(r => r.date < start).forEach(r => {
    if ((r.type === "Borrowed" || r.type === "Repayment") && r.date < countsFrom) return;
    const net = netAmount(r.type, r.amount, r.payment, lists.cards);
    carried += net;
    if (net > 0) hadMoney = true;
  });

  // Money between family members. For the whole family it cancels out.
  const moves = {};
  let sent = 0, received = 0;
  if (who) rows.filter(r => r.type === "Sent" && r.date < end).forEach(r => {
    const from = personKey(r), to = sentTo(r);
    if (from === to || (from !== who && to !== who)) return;
    if (r.date < start) {
      carried += to === who ? r.amount : -r.amount;
      if (to === who) hadMoney = true;
      return;
    }
    const other = from === who ? to : from;
    const p = moves[other] = moves[other] || { name: shortName(other, persons[other], nicks), sent: 0, received: 0 };
    if (from === who) { p.sent += r.amount; sent += r.amount; }
    else { p.received += r.amount; received += r.amount; count++; }
  });
  const cash = {};    // spending that wasn't on a card, per tag
  const days = new Array(new Date(year, month + 1, 0).getDate()).fill(0); // everyday spending per day
  const prev = { count: 0, income: 0, expense: 0, savings: 0, cats: {} }; // the month before

  all.forEach(r => {
    // Running balances (all months up to the end of the selected one)
    if (r.date < end) {
      if ((r.type === "Expense" || r.type === "Fixed") && cards[r.payment]) cards[r.payment].due += r.amount;
      if (r.type === "Transfer" && cards[r.category]) cards[r.category].due -= r.amount;
    }
    if (r.date >= prevStart && r.date < start) {
      prev.count++;
      if (r.type === "Income") prev.income += r.amount;
      if (r.type === "Savings") prev.savings += r.amount;
      if (r.type === "Expense" || r.type === "Fixed") {
        prev.expense += r.amount;
        prev.cats[r.category] = (prev.cats[r.category] || 0) + r.amount;
      }
    }
    if (!inMonth(r)) return;
    count++;
    if (r.type === "Sent") return;
    sum[r.type] += r.amount;
    if (r.type === "Income") earnings.push(detail(r));
    if (r.type === "Borrowed" && r.date >= countsFrom) borrowedIn += r.amount;
    if (r.type === "Repayment" && r.date >= countsFrom) repaidOut += r.amount;
    if (r.type === "Expense") days[r.date.getDate() - 1] += r.amount;
    const b = bucket[r.type];
    if (b) cats[b][r.category] = (cats[b][r.category] || 0) + r.amount;
    if (r.type === "Expense" || r.type === "Fixed") {
      if (cards[r.payment]) { cards[r.payment].spent += r.amount; cardSpent += r.amount; cards[r.payment].items.push(detail(r)); }
      else cash[r.category] = (cash[r.category] || 0) + r.amount;
    }
    if (r.type === "Transfer" && cards[r.category]) cards[r.category].paid += r.amount;
    const key = personKey(r) || "Unknown";
    const p = people[key] = people[key] || { key: key, name: persons[key] || key, income: 0, expense: 0 };
    if (r.type === "Income") p.income += r.amount;
    if (r.type === "Expense" || r.type === "Fixed") p.expense += r.amount;
  });

  // Debts up to the end of the month: those still open, and those touched during it
  const touched = {};
  all.filter(inMonth).forEach(r => { if (r.type === "Borrowed" || r.type === "Repayment") touched[debtKey(r.note)] = true; });
  const owedTo = debts(all.filter(r => r.date < end));
  const r2 = v => Math.round(v * 100) / 100;
  const sorted = o => Object.keys(o).map(k => ({ name: k, amount: r2(o[k]) })).sort((a, b) => b.amount - a.amount);
  return {
    ok: true, rev: rev, year: year, month: month, scope: who ? d.scope : "family", count: count,
    income: r2(sum.Income),
    expense: r2(sum.Expense + sum.Fixed), // total spending
    everyday: r2(sum.Expense), fixed: r2(sum.Fixed),
    savings: r2(sum.Savings),
    borrowed: r2(sum.Borrowed), repaid: r2(sum.Repayment), owe: r2(totalOwed(owedTo)),
    debts: owedTo.filter(p => p.left > 0.005 || touched[debtKey(p.name)]),
    card_paid: r2(sum.Transfer), card_spent: r2(cardSpent),
    cash_spent: r2(sum.Expense + sum.Fixed - cardSpent), cash_categories: sorted(cash),
    carried: r2(carried), had_money: hadMoney,
    left: r2(carried + sum.Income - (sum.Expense + sum.Fixed - cardSpent) - sum.Savings - sum.Transfer - sent + received + borrowedIn - repaidOut),
    borrowed_in: r2(borrowedIn), repaid_out: r2(repaidOut),
    sent: r2(sent), received: r2(received),
    moves: Object.keys(moves).map(k => ({ name: moves[k].name, sent: r2(moves[k].sent), received: r2(moves[k].received) })),
    cards: Object.keys(cards).map(k => cards[k])
      .filter(c => c.spent || c.paid || Math.abs(c.due) > 0.005)
      .map(c => ({ name: c.name, spent: r2(c.spent), paid: r2(c.paid), due: r2(c.due), items: c.items.sort((a, b) => b.ts - a.ts) })),
    expense_categories: sorted(cats.Expense),
    fixed_categories: sorted(cats.Fixed),
    savings_categories: sorted(cats.Savings),
    income_categories: sorted(cats.Income),
    earnings: earnings.sort((a, b) => b.ts - a.ts),
    people: Object.keys(people).map(k => people[k]).sort((a, b) => b.expense - a.expense),
    persons: Object.keys(persons).map(k => ({ key: k, name: persons[k], short: shortName(k, persons[k], nicks), me: k === me.email })),
    days: days.map(r2),
    budgets: readBudgets(),
    previous: {
      count: prev.count, income: r2(prev.income), expense: r2(prev.expense), savings: r2(prev.savings),
      categories: sorted(prev.cats)
    }
  };
}

/** Identifies who logged a row: the email, or the name on rows typed into the sheet by hand. */
function personKey(r) {
  return r.email || r.user;
}

// ----------------------------------------------------------------------------
// Monthly limits per tag (Budgets tab: Tag | Monthly limit; editable in the sheet too)
// ----------------------------------------------------------------------------
function readBudgets() {
  const sh = book().getSheetByName("Budgets");
  if (!sh) return [];
  return sh.getRange("A2:B").getValues()
    .map(r => ({ name: String(r[0]).trim(), limit: Number(r[1]) || 0 }))
    .filter(b => b.name && b.limit > 0);
}

/** Sets the family's monthly limit for a spending tag; 0 removes it. */
function setBudget(me, d) {
  requireAdmin(me);
  const name = String(d.category || "").trim();
  const limit = Math.max(0, Number(d.limit) || 0);
  const lists = readLists();
  const known = lists.expense_categories.concat(lists.fixed_categories, readBudgets().map(b => b.name));
  if (known.indexOf(name) < 0) throw new ApiError("That tag isn't in the Lists tab");

  const ss = book();
  let sh = ss.getSheetByName("Budgets");
  if (!sh) {
    sh = ss.insertSheet("Budgets");
    sh.getRange("A1:B1").setValues([["Tag", "Monthly limit"]]).setFontWeight("bold").setBackground("#E2E8F0");
    sh.setColumnWidth(1, 220);
    sh.setColumnWidth(2, 140);
  }
  const left = readBudgets().filter(b => b.name !== name);
  if (limit > 0) left.push({ name: name, limit: limit });
  sh.getRange("A2:B").clearContent();
  if (left.length) sh.getRange(2, 1, left.length, 2).setValues(left.map(b => [b.name, b.limit]));
  return { ok: true, budgets: left };
}

// ----------------------------------------------------------------------------
// SETUP: run once from the Apps Script editor (safe to re-run; keeps your data)
// ----------------------------------------------------------------------------
function setup() {
  setupLists();
  withLock(() => { // nobody's entry can arrive halfway through
    renameTag("Rent – Home (native)", "Rent V&B");
    addTag(L.FIXED, "Grocery");
    salaryToIncome();
    refreshNetAmounts();
  });
  buildDashboard();
  buildAnnualDashboard();
  // Remove the blank default tab of a brand-new spreadsheet
  const ss = book();
  const blank = ss.getSheetByName("Sheet1");
  if (blank && blank.getLastRow() === 0 && ss.getSheets().length > 1) ss.deleteSheet(blank);
  const dash = ss.getSheetByName("Dashboard");
  if (dash) { ss.setActiveSheet(dash); ss.moveActiveSheet(1); }
}

/** Renames a tag in the lists, the limits and every entry that uses it. */
function renameTag(from, to) {
  const swap = (sh, a1) => {
    if (!sh) return;
    const range = sh.getRange(a1), row = range.getRow(), col = range.getColumn();
    range.getValues().forEach((r, i) => r.forEach((v, j) => {
      if (String(v).trim() === from) sh.getRange(row + i, col + j).setValue(to);
    }));
  };
  const ss = book();
  swap(ss.getSheetByName("Lists"), "A2:G");
  swap(ss.getSheetByName("Budgets"), "A2:A");
  swap(ss.getSheetByName("Expenses"), "C2:C");
}

/** Once: "Salary" becomes "Income", and the entries that used it keep the word as their note. */
function salaryToIncome() {
  const props = PropertiesService.getScriptProperties();
  if (props.getProperty("salaryRenamed")) return;
  const sh = expensesSheet();
  readRows(sh).forEach(r => {
    if (r.type === "Income" && r.category.trim() === OLD_INCOME_TAG && !r.note) sh.getRange(r.row, COL.NOTE).setValue(OLD_INCOME_TAG);
  });
  renameTag(OLD_INCOME_TAG, INCOME_TAG);
  props.setProperty("salaryRenamed", "1");
}

/** Adds a tag to the end of a Lists column, if it isn't there. */
function addTag(col, tag) {
  const l = listsSheet();
  const vals = l.getRange(col + "2:" + col).getValues().map(r => String(r[0]).trim());
  if (vals.indexOf(tag) >= 0) return;
  let n = vals.length;
  while (n && !vals[n - 1]) n--;
  l.getRange(n + 2, col.charCodeAt(0) - 64).setValue(tag);
}

/** Works out the Net Amount column again for every entry. */
function refreshNetAmounts() {
  const sh = expensesSheet(), rows = readRows(sh), cards = readLists().cards;
  if (rows.length) sh.getRange(2, COL.NET, rows.length, 1)
    .setValues(rows.map(r => [netAmount(r.type, r.amount, r.payment, cards)]));
}

function setupLists() {
  const ss = book();
  let lists = ss.getSheetByName("Lists");
  if (!lists) lists = ss.insertSheet("Lists");

  const props = PropertiesService.getScriptProperties();
  const fresh = props.getProperty("listsVersion") !== LISTS_VERSION;
  const write = (c, values) => {
    const range = lists.getRange(c + "2:" + c);
    const existing = range.getValues().map(r => String(r[0]).trim()).filter(String);
    if (fresh || !existing.length) {
      range.clearContent();
      lists.getRange(2, range.getColumn(), values.length, 1).setValues(values.map(v => [v]));
    }
  };
  lists.getRange("A1:G1").setValues([["Expense", "Income", "Payment methods", "Family emails", "Cards", "Savings", "Fixed expenses"]])
    .setFontWeight("bold").setBackground("#E2E8F0");
  write(L.EXP, EXPENSE_CATEGORIES);
  write(L.INC, INCOME_CATEGORIES);
  write(L.PAY, PAYMENT_METHODS);
  write(L.CARDS, CARDS);
  write(L.SAV, SAVINGS_CATEGORIES);
  write(L.FIXED, FIXED_CATEGORIES);
  props.setProperty("listsVersion", LISTS_VERSION);

  // Column D keeps only family email addresses
  const emails = memberEmailsRaw(lists).filter(v => v.indexOf("@") > 0);
  lists.getRange("D2:D").clearContent();
  if (emails.length) lists.getRange(2, 4, emails.length, 1).setValues(emails.map(v => [v]));
  lists.getRange("I1").setValue("Admin (script owner): " + adminEmail()).setFontColor("#64748B");
  lists.getRange("I2").setValue("Tags with special meaning: \"" + BORROW_TAG + "\" (Income) is debt; \"" + REPAY_TAG +
    "\" (Fixed) pays it back. Cards are payment options and also the card-bill tags.").setFontColor("#64748B");
  lists.getRange("I4").setValue("Borrowed and repaid money counts in Left from:").setFontColor("#64748B");
  const from = lists.getRange(BORROW_FROM_CELL);
  if (!(from.getValue() instanceof Date)) from.setValue(new Date(BORROW_COUNTS_FROM));
  from.setNumberFormat("dd-mmm-yyyy hh:mm").setHorizontalAlignment("left");
  lists.setColumnWidth(9, 160);
  for (let c = 1; c <= 7; c++) lists.setColumnWidth(c, 190);

  const log = expensesSheet();
  log.setColumnWidth(1, 150); log.setColumnWidth(2, 100); log.setColumnWidth(3, 180);
  log.setColumnWidth(4, 110); log.setColumnWidth(5, 140); log.setColumnWidth(6, 110); log.setColumnWidth(7, 120);
  log.setColumnWidth(10, 220);
  log.getRange("C2:C" + N).clearDataValidations();
  log.getRange("E2:E" + N).clearDataValidations();
  log.getRange("F2:F" + N).clearDataValidations();
  return lists;
}

// ----------------------------------------------------------------------------
// Formula helpers shared by both dashboards
// ----------------------------------------------------------------------------
const XR = {
  date: `Expenses!$A$2:$A$${N}`, type: `Expenses!$B$2:$B$${N}`, cat: `Expenses!$C$2:$C$${N}`,
  amt: `Expenses!$D$2:$D$${N}`, pay: `Expenses!$E$2:$E$${N}`
};
/** SUMIFS over one or more entry types, with extra "criteria range, criterion" pairs. */
function sumTypes(types, extra) {
  return types.map(t => `IFERROR(SUMIFS(${XR.amt},${XR.type},"${t}"${extra ? "," + extra : ""}),0)`).join("+");
}

/** Borrowed minus repaid, as far as it counts in what's left. */
function loansInHand(period) {
  const counted = `${period},${XR.date},">="&Lists!$I$5`;
  return `(${sumTypes(["Borrowed"], counted)})-(${sumTypes(["Repayment"], counted)})`;
}

/** What was left when the month starting at `start` began: everything before it. */
function carriedOver(start) {
  const before = `${XR.date},"<"&${start}`;
  return `(${sumTypes(["Income"], before)})-(${sumTypes(["Expense", "Fixed", "Savings", "Transfer"], before)})` +
    `+${cardSpend("0", start)}+${loansInHand(before)}`;
}

/** Spending paid with any card in the Lists tab, from one date up to (not including) another. */
function cardSpend(from, to) {
  return `SUMPRODUCT(((${XR.type}="Expense")+(${XR.type}="Fixed"))*(${XR.date}>=${from})*(${XR.date}<${to})*` +
    `(${XR.pay}<>"")*ISNUMBER(MATCH(${XR.pay},Lists!$${L.CARDS}$2:$${L.CARDS}$50,0)),${XR.amt})`;
}

function colLetter(n) {
  let s = "";
  while (n > 0) { const m = (n - 1) % 26; s = String.fromCharCode(65 + m) + s; n = Math.floor((n - 1) / 26); }
  return s;
}

// ----------------------------------------------------------------------------
// MONTHLY DASHBOARD
// ----------------------------------------------------------------------------
function buildDashboard() {
  const ss = book();
  let d = ss.getSheetByName("Dashboard");
  if (!d) d = ss.insertSheet("Dashboard");

  d.getCharts().forEach(c => d.removeChart(c));
  d.clear();
  d.getRange(1, 1, d.getMaxRows(), d.getMaxColumns()).breakApart();
  d.setHiddenGridlines(true);

  const widths = [40, 190, 70, 110, 100, 30, 340, 30, 190, 70, 110, 100, 30, 340];
  widths.forEach((w, i) => d.setColumnWidth(i + 1, w));

  const INR = '"₹"#,##0.00';
  const NAVY = "#1E293B", BLUE = "#2563EB", RED = "#DC2626", GREEN = "#16A34A", VIOLET = "#7C3AED", AMBER = "#B45309";
  const BORDER_COL = "#E2E8F0";
  const month = `${XR.date},">="&$C$4,${XR.date},"<"&EDATE($C$4,1)`;

  // Header & month picker
  d.getRange("B2:N2").merge().setBackground("#0F172A");
  d.getRange("B2").setValue("SHAKETRACK FINANCIAL DASHBOARD").setFontSize(16).setFontWeight("bold").setFontColor("#FFFFFF")
    .setVerticalAlignment("middle");
  d.getRange("B4").setValue("Selected month:").setFontWeight("bold").setFontColor("#334155");
  d.getRange("C4:D4").merge();
  d.getRange("C4").setValue(new Date(new Date().getFullYear(), new Date().getMonth(), 1))
    .setNumberFormat("mmmm yyyy").setFontWeight("bold").setBackground("#FEF3C7").setFontColor("#92400E")
    .setHorizontalAlignment("center");
  d.getRange("E4").setValue("Year:").setFontWeight("bold").setFontColor("#334155").setHorizontalAlignment("right");
  d.getRange("F4").setFormula("=YEAR(C4)").setFontWeight("bold").setFontColor(NAVY).setHorizontalAlignment("center");

  d.getRange("I4").setValue("Carried over from last month:").setFontWeight("bold").setFontColor("#334155");
  d.getRange("J4:K4").merge().setFormula(`=${carriedOver("$C$4")}`).setFontWeight("bold").setFontColor(NAVY)
    .setNumberFormat('"₹"#,##0.00;[Red]-"₹"#,##0.00').setHorizontalAlignment("right");

  // KPI cards: Income | Spent | Saved | Left
  const kpi = (range, title, color, light, formula, sub) => {
    const top = d.getRange(range);
    const c0 = top.getColumn(), w = top.getNumColumns();
    d.getRange(6, c0, 1, w).merge().setValue(title).setFontWeight("bold").setFontSize(10).setFontColor(color).setBackground(light);
    d.getRange(7, c0, 2, w).merge().setFormula(formula).setFontSize(20).setFontWeight("bold").setFontColor(color)
      .setNumberFormat(INR).setHorizontalAlignment("center").setVerticalAlignment("middle");
    d.getRange(9, c0, 1, w).merge().setFormula(sub).setFontSize(9).setFontColor("#64748B").setHorizontalAlignment("center")
      .setBackground("#F8FAFC");
    d.getRange(6, c0, 4, w).setBorder(true, true, true, true, false, false, BORDER_COL, SpreadsheetApp.BorderStyle.SOLID);
  };
  const onCards = cardSpend("$C$4", "EDATE($C$4,1)");
  const owe = `(${sumTypes(["Borrowed"], `${XR.date},"<"&EDATE($C$4,1)`)})-(${sumTypes(["Repayment"], `${XR.date},"<"&EDATE($C$4,1)`)})`;
  kpi("B6:D6", "INCOME", BLUE, "#EFF6FF", `=${sumTypes(["Income"], month)}`,
    `="Borrowed this month: "&TEXT(${sumTypes(["Borrowed"], month)},"#,##0")`);
  // Same as the app: switching an entry between a card and GPay moves it between these two figures
  kpi("E6:G6", "SPENT (NOT ON CARDS)", RED, "#FEF2F2", `=${sumTypes(["Expense", "Fixed"], month)}-${onCards}`,
    `="Spent on cards: "&TEXT(${onCards},"#,##0")`);
  kpi("I6:K6", "SAVED", VIOLET, "#F5F3FF", `=${sumTypes(["Savings"], month)}`,
    `=IF(B7=0,"",TEXT(I7/B7,"0%")&" of income")`);
  kpi("L6:N6", "LEFT", GREEN, "#F0FDF4", `=J4+B7-E7-I7-(${sumTypes(["Transfer"], month)})+${loansInHand(month)}`, `="You owe (all time): "&TEXT(${owe},"#,##0")`);
  d.getRange("L7").setNumberFormat('"₹"#,##0.00;[Red]-"₹"#,##0.00'); // red when overspent

  d.getRange("B10:N10").merge().setFormula(
    `="Card bills paid this month: "&TEXT(${sumTypes(["Transfer"], month)},"#,##0")&"   ·   Loan repaid: "&TEXT(${sumTypes(["Repayment"], month)},"#,##0")&"   ·   Card purchases come off Left when the bill is paid"`
  ).setFontColor("#475569").setFontSize(9).setFontStyle("italic");

  // Category tables follow the Lists tab live: edit tags there and these update.
  const t1 = breakdownTable(d, { row: 12, col: 2, list: L.EXP, types: ["Expense"], slots: 15,
    title: "EVERYDAY EXPENSES", dark: "#991B1B", light: "#FEE2E2", bar: RED, month: month });
  breakdownTable(d, { row: 12, col: 9, list: L.INC, types: ["Income", "Borrowed"], slots: 8,
    title: "INCOME (BORROWED SHOWN SEPARATELY)", dark: "#1E40AF", light: "#DBEAFE", bar: BLUE, month: month });
  const r2 = t1 + 3;
  const t2 = breakdownTable(d, { row: r2, col: 2, list: L.FIXED, types: ["Fixed", "Repayment"], slots: 15,
    title: "FIXED EXPENSES", dark: "#9A3412", light: "#FFEDD5", bar: AMBER, month: month });
  breakdownTable(d, { row: r2, col: 9, list: L.SAV, types: ["Savings"], slots: 8,
    title: "SAVINGS", dark: "#5B21B6", light: "#EDE9FE", bar: VIOLET, month: month });
  const r3 = t2 + 3;
  breakdownTable(d, { row: r3, col: 2, list: L.CARDS, types: ["Transfer"], slots: 8,
    title: "CARD BILLS PAID (NOT SPENDING)", dark: "#1E3A8A", light: "#DBEAFE", bar: BLUE, month: month });
  breakdownTable(d, { row: r3, col: 9, list: L.CARDS, types: ["Expense", "Fixed"], slots: 8, matchPayment: true,
    title: "SPENT WITH EACH CARD", dark: "#334155", light: "#E2E8F0", bar: NAVY, month: month });
  d.getDataRange().setFontFamily("Arial");

  try {
    const pie = (row, col, labelCol, amtCol, n, title) => d.insertChart(d.newChart()
      .setChartType(Charts.ChartType.PIE)
      .addRange(d.getRange(row + 1, labelCol, n + 1, 1))
      .addRange(d.getRange(row + 1, amtCol, n + 1, 1))
      .setNumHeaders(1).setPosition(row, col, 0, 0)
      .setOption("title", title).setOption("pieHole", 0.5)
      .setOption("width", 340).setOption("height", 280)
      .setOption("legend", { position: "right", textStyle: { fontSize: 10 } })
      .build());
    pie(12, 7, 2, 4, 15, "Everyday expenses");
    pie(r2, 7, 2, 4, 15, "Fixed expenses");
    pie(12, 14, 9, 11, 8, "Income");
    pie(r2, 14, 9, 11, 8, "Savings");
  } catch (_e) {}
}

/**
 * One table: Category | % | Amount | Share. Rows come from Lists!<list> (FILTER, live).
 * Amount = this month's entries of the given types with that category (or paid with that
 * card, when matchPayment). Returns the row of its TOTAL line.
 */
function breakdownTable(d, o) {
  const INR = '"₹"#,##0.00', PCT = '0%';
  const c = o.col, head = o.row, first = o.row + 2, last = first + o.slots - 1;
  const Lc = n => colLetter(c + n); // 0 name, 1 %, 2 amount, 3 bar
  const names = `${Lc(0)}${first}:${Lc(0)}${last}`;
  const amts = `${Lc(2)}${first}:${Lc(2)}${last}`;
  const matchCol = o.matchPayment ? XR.pay : XR.cat;
  const total = sumTypes(o.types, o.month);

  d.getRange(head, c, 1, 4).merge().setValue(o.title).setBackground(o.dark).setFontColor("#FFFFFF").setFontWeight("bold");
  d.getRange(head + 1, c, 1, 4).setValues([[o.matchPayment ? "Card" : "Category", "%", "Amount", "Share"]])
    .setBackground(o.light).setFontColor(o.dark).setFontWeight("bold");
  d.getRange(first, c).setFormula(
    `=IFERROR(ARRAY_CONSTRAIN(FILTER(Lists!$${o.list}$2:$${o.list}, Lists!$${o.list}$2:$${o.list}<>""), ${o.slots}, 1), "")`);
  // One formula per row: SUMIFS does not evaluate row by row inside ARRAYFORMULA
  const amtF = [], pctF = [];
  for (let r = first; r <= last; r++) {
    const name = `${Lc(0)}${r}`;
    amtF.push([`=IF(${name}="", "", ${sumTypes(o.types, `${matchCol},${name},${o.month}`)})`]);
    pctF.push([`=IF(${name}="", "", IF(SUM(${amts})=0, 0, ${Lc(2)}${r}/SUM(${amts})))`]);
  }
  d.getRange(first, c + 2, o.slots, 1).setFormulas(amtF);
  d.getRange(first, c + 1, o.slots, 1).setFormulas(pctF);
  const bars = [];
  for (let r = first; r <= last; r++) {
    bars.push([`=IF(N(${Lc(2)}${r})=0,"",SPARKLINE(N(${Lc(1)}${r}),{"charttype","bar";"max",1;"color1","${o.bar}"}))`]);
  }
  d.getRange(first, c + 3, o.slots, 1).setFormulas(bars);
  d.getRange(first, c, o.slots, 1).setFontColor("#1E293B");
  d.getRange(first, c + 1, o.slots, 1).setNumberFormat(PCT);
  d.getRange(first, c + 2, o.slots, 1).setNumberFormat(INR);

  const other = last + 1, tot = last + 2;
  if (!o.matchPayment) {
    // Money under tags that aren't (or are no longer) in the Lists tab
    d.getRange(other, c + 2).setFormula(`=IF(ABS((${total})-SUM(${amts}))<0.005, "", (${total})-SUM(${amts}))`).setNumberFormat(INR);
    d.getRange(other, c).setFormula(`=IF(${Lc(2)}${other}="", "", "Other (not in Lists)")`).setFontColor("#64748B").setFontStyle("italic");
  }
  d.getRange(tot, c, 1, 4).setBackground(o.light).setFontColor(o.dark).setFontWeight("bold");
  d.getRange(tot, c).setValue("TOTAL");
  d.getRange(tot, c + 2).setFormula(o.matchPayment ? `=SUM(${amts})` : `=${total}`).setNumberFormat(INR);
  d.getRange(head, c, 2, 4).setBorder(true, true, true, true, true, true, "#E2E8F0", SpreadsheetApp.BorderStyle.SOLID);
  d.getRange(tot, c, 1, 4).setBorder(true, true, true, true, false, false, "#E2E8F0", SpreadsheetApp.BorderStyle.SOLID);
  return tot;
}

// ----------------------------------------------------------------------------
// ANNUAL VIEW (month-by-month; category rows follow the Lists tab live)
// ----------------------------------------------------------------------------
function buildAnnualDashboard() {
  const ss = book();
  let a = ss.getSheetByName("Annual View");
  if (!a) a = ss.insertSheet("Annual View");

  a.getCharts().forEach(c => a.removeChart(c));
  a.clear();
  a.getRange(1, 1, a.getMaxRows(), a.getMaxColumns()).breakApart();
  a.setHiddenGridlines(true);
  a.setFrozenRows(0);

  a.setColumnWidth(1, 210);
  for (let c = 2; c <= 13; c++) a.setColumnWidth(c, 90);
  a.setColumnWidth(14, 110);

  const INR = '"₹"#,##0.00';
  const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
  const mStart = m => `DATE($B$3,${m + 1},1)`;
  const inMonth = m => `${XR.date},">="&${mStart(m)},${XR.date},"<"&EDATE(${mStart(m)},1)`;

  a.getRange("A1:N1").merge().setBackground("#0F172A");
  a.getRange("A1").setValue("ANNUAL VIEW (MONTH BY MONTH)").setFontColor("#FFFFFF").setFontSize(14).setFontWeight("bold");
  a.getRange("A3").setValue("Year:").setFontWeight("bold");
  a.getRange("B3").setFormula("=YEAR(Dashboard!C4)").setFontWeight("bold").setBackground("#FEF3C7")
    .setFontColor("#92400E").setHorizontalAlignment("center");
  a.getRange(5, 1, 1, 14).setValues([["Category / Metric"].concat(MONTHS, ["Year total"])])
    .setFontWeight("bold").setBackground("#334155").setFontColor("#FFFFFF");
  a.getRange(5, 2, 1, 13).setHorizontalAlignment("center");

  // Section: title row, one row per tag (from Lists), then a total of `totalTypes`.
  const section = (startRow, title, list, types, totalTypes, slots, dark, light, totalLabel) => {
    a.getRange(startRow, 1, 1, 14).merge().setValue(title).setBackground(dark).setFontColor("#FFFFFF").setFontWeight("bold");
    const first = startRow + 1, last = first + slots - 1, names = `$A${first}:$A${last}`;
    a.getRange(first, 1).setFormula(
      `=IFERROR(ARRAY_CONSTRAIN(FILTER(Lists!$${list}$2:$${list}, Lists!$${list}$2:$${list}<>""), ${slots}, 1), "")`);
    // One formula per cell: SUMIFS does not evaluate row by row inside ARRAYFORMULA
    const grid = [];
    for (let r = first; r <= last; r++) {
      const row = [];
      for (let m = 0; m < 12; m++) row.push(`=IF($A${r}="", "", ${sumTypes(types, `${XR.cat},$A${r},${inMonth(m)}`)})`);
      grid.push(row);
    }
    a.getRange(first, 2, slots, 12).setFormulas(grid);
    const rowTotals = [];
    for (let r = first; r <= last; r++) rowTotals.push([`=IF($A${r}="", "", SUM(B${r}:M${r}))`]);
    a.getRange(first, 14, slots, 1).setFormulas(rowTotals).setFontWeight("bold");
    const tot = last + 1, totals = [];
    for (let m = 0; m < 12; m++) totals.push(`=${sumTypes(totalTypes, inMonth(m))}`);
    totals.push(`=SUM(B${tot}:M${tot})`);
    a.getRange(tot, 1).setValue(totalLabel);
    a.getRange(tot, 2, 1, 13).setFormulas([totals]);
    a.getRange(tot, 1, 1, 14).setFontWeight("bold").setBackground(light).setFontColor(dark);
    return tot;
  };

  const incTot = section(6, "INCOME", L.INC, ["Income", "Borrowed"], ["Income"], 8, "#1E40AF", "#DBEAFE", "TOTAL INCOME (excl. borrowed)");
  const expTot = section(incTot + 2, "EVERYDAY EXPENSES", L.EXP, ["Expense"], ["Expense"], 15, "#991B1B", "#FEE2E2", "TOTAL EVERYDAY");
  const fixTot = section(expTot + 2, "FIXED EXPENSES", L.FIXED, ["Fixed", "Repayment"], ["Fixed"], 15, "#9A3412", "#FFEDD5", "TOTAL FIXED (excl. loan repaid)");
  const savTot = section(fixTot + 2, "SAVINGS", L.SAV, ["Savings"], ["Savings"], 8, "#5B21B6", "#EDE9FE", "TOTAL SAVED");

  // Summary
  const s = savTot + 2;
  a.getRange(s, 1, 1, 14).merge().setValue("SUMMARY").setBackground("#14532D").setFontColor("#FFFFFF").setFontWeight("bold");
  const rows = [
    ["TOTAL SPENDING", m => `=${colLetter(m + 2)}${expTot}+${colLetter(m + 2)}${fixTot}`],
    ["LEFT (cards count when the bill is paid)", m => {
      const c = colLetter(m + 2); // carried over + income - (spending - on cards) - savings - card bills + borrowed - repaid
      return `=IF(${mStart(m)}>TODAY(),"",${c}${s + 8}+${c}${incTot}-(${c}${s + 1}-${c}${s + 7})-${c}${savTot}-${c}${s + 6}+${loansInHand(inMonth(m))})`;
    }],
    ["SAVINGS RATE", m => `=IF(${colLetter(m + 2)}${incTot}=0,"",${colLetter(m + 2)}${savTot}/${colLetter(m + 2)}${incTot})`],
    ["BORROWED", m => `=${sumTypes(["Borrowed"], inMonth(m))}`],
    ["LOAN REPAID", m => `=${sumTypes(["Repayment"], inMonth(m))}`],
    ["CARD BILLS PAID (not spending)", m => `=${sumTypes(["Transfer"], inMonth(m))}`],
    ["SPENT ON CARDS", m => `=${cardSpend(mStart(m), `EDATE(${mStart(m)},1)`)}`],
    ["CARRIED OVER FROM THE MONTH BEFORE", m => `=IF(${mStart(m)}>TODAY(),"",${m ? `${colLetter(m + 1)}${s + 2}` : carriedOver(mStart(0))})`]
  ];
  rows.forEach((def, i) => {
    const r = s + 1 + i, f = [];
    for (let m = 0; m < 12; m++) f.push(def[1](m));
    // Year column: a sum, except the rate (from the year totals), what's left (now, or at the year's end)
    // and what was carried over (into the year)
    f.push(def[0] === "SAVINGS RATE" ? `=IF(N${incTot}=0,"",N${savTot}/N${incTot})`
      : def[0].indexOf("LEFT") === 0 ? `=IF(COUNT(B${r}:M${r})=0,"",INDEX(B${r}:M${r},1,COUNT(B${r}:M${r})))`
      : def[0].indexOf("CARRIED") === 0 ? `=B${r}` : `=SUM(B${r}:M${r})`);
    a.getRange(r, 1).setValue(def[0]);
    const fmt = def[0] === "SAVINGS RATE" ? "0%" : /^(LEFT|CARRIED)/.test(def[0]) ? '"₹"#,##0.00;[Red]-"₹"#,##0.00' : INR;
    a.getRange(r, 2, 1, 13).setFormulas([f]).setNumberFormat(fmt);
    a.getRange(r, 1, 1, 14).setFontWeight(i < 3 ? "bold" : "normal")
      .setBackground(i < 3 ? "#DCFCE7" : "#F8FAFC").setFontColor(i < 3 ? "#15803D" : "#475569");
  });
  const lastRow = s + rows.length;

  a.getRange(6, 2, savTot - 5, 13).setNumberFormat(INR);
  a.getRange(5, 1, lastRow - 4, 14).setBorder(true, true, true, true, true, true, "#E2E8F0", SpreadsheetApp.BorderStyle.SOLID);
  a.getDataRange().setFontFamily("Arial");
  a.setFrozenRows(5);
}
