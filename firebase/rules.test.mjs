// Copyright (C) 2026 Hleb Kukleuski <hlebkukleuskiprojectssupport@gmail.com>
// SPDX-License-Identifier: GPL-3.0-or-later

import assert from "node:assert/strict";
import test from "node:test";

const authHost = process.env.FIREBASE_AUTH_EMULATOR_HOST;
const databaseHost = process.env.FIREBASE_DATABASE_EMULATOR_HOST;
const project = process.env.GCLOUD_PROJECT;
assert.ok(authHost && databaseHost && project, "run through: firebase emulators:exec --project demo-fullfilestudio");
const namespace = `${project}-default-rtdb`;

async function signUp() {
  const res = await fetch(`http://${authHost}/identitytoolkit.googleapis.com/v1/accounts:signUp?key=demo-key`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ returnSecureToken: true })
  });
  assert.equal(res.status, 200);
  const body = await res.json();
  return { uid: body.localId, token: body.idToken };
}

async function request(method, path, user, body) {
  const auth = user ? `&auth=${encodeURIComponent(user.token)}` : "";
  const res = await fetch(`http://${databaseHost}/${path}.json?ns=${namespace}${auth}`, {
    method,
    headers: { "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body)
  });
  return { status: res.status, body: await res.text() };
}

const now = { ".sv": "timestamp" };
const rating = (stars) => ({ stars, version: "1.0.0", updatedAt: now });
const sponsor = (name) => ({ name, since: now });

test("ratings are writable only by their own anonymous user", async () => {
  const alice = await signUp();
  const bob = await signUp();
  assert.equal((await request("PUT", `ratings/${alice.uid}`, null, rating(5))).status, 401);
  assert.equal((await request("PUT", `ratings/${alice.uid}`, alice, rating(5))).status, 200);
  assert.equal((await request("PUT", `ratings/${alice.uid}`, bob, rating(1))).status, 401);
  assert.equal((await request("PUT", `ratings/${alice.uid}`, alice, rating(2))).status, 401, "10 s throttle");
  assert.equal((await request("DELETE", `ratings/${alice.uid}`, alice)).status, 401);
  const listed = JSON.parse((await request("GET", "ratings", null)).body);
  assert.equal(listed[alice.uid].stars, 5);
});

test("ratings reject out-of-range values, client timestamps and extra fields", async () => {
  for (const payload of [
    rating(0), rating(6), rating(4.5), rating("5"),
    { stars: 5, version: "1", updatedAt: 1 },
    { ...rating(5), extra: true },
    { stars: 5, updatedAt: now }
  ]) {
    const user = await signUp();
    assert.equal((await request("PUT", `ratings/${user.uid}`, user, payload)).status, 401, JSON.stringify(payload));
  }
});

test("valid nicknames in every supported alphabet are published immediately", async () => {
  for (const name of ["Jane Doe", "O'Brien", "neo_42", "Anna-Maria", "J\u00FCrgen M\u00FCller", "Za\u017C\u00F3\u0142\u0107", "\u041A\u0430\u0440\u043B", "\u0490\u0430\u043D\u043D\u0430", "\u674E\u5C0F\u9F99", "a".repeat(32)]) {
    const user = await signUp();
    assert.equal((await request("PUT", `sponsors/${user.uid}`, user, sponsor(name))).status, 200, name);
    const wall = JSON.parse((await request("GET", "sponsors", null)).body);
    assert.equal(wall[user.uid].name, name);
  }
});

test("nicknames that could carry a link or spoof another name are rejected", async () => {
  const rejected = [
    "example.com", "https://example", "http example", "HTTP Jane", "www example", "WwW x",
    "t.me/jane", "jane@mail", "@jane", "a/b", "a:b", "a\\b", "a#b", "a?b", "a%2Fb", "a&b",
    "example\uFF0Ecom", "example\u3002com", "example\u2024com", "example\u00B7com", "jane\uFF20mail",
    "P\u0430ypal", "Jane\u0414", "\u674ELi", "Ja\u200Bne", "\u202Eenaj", "Ja\u0301\u0301ne", "\u0411\u0483\u0411",
    "Jane\u00AD", "\uFEFFJane", "\u001CJane", "\uFF2A\uFF41\uFF4E\uFF45", "\uD83C\uDFA9\uD83C\uDFA9", "Jane\u00D7Doe",
    "J", "a".repeat(33), "1234", "-- __", " Jane", "Jane ", "Jane  Doe", "Jane\tDoe", "<b>Jane</b>", "Quote\"Name"
  ];
  const user = await signUp();
  for (const name of rejected) {
    assert.equal((await request("PUT", `sponsors/${user.uid}`, user, sponsor(name))).status, 401, JSON.stringify(name));
  }
  assert.equal((await request("PUT", `sponsors/${user.uid}`, user, { name: "Jane", since: now, link: "https://example.com" })).status, 401);
  assert.equal((await request("PUT", `sponsors/${user.uid}`, user, { name: "Jane", since: 1 })).status, 401);
  assert.equal((await request("PUT", `sponsors/${user.uid}`, user, { name: 42, since: now })).status, 401);
});

test("only the owner can change or remove a nickname, and edits are throttled", async () => {
  const alice = await signUp();
  const mallory = await signUp();
  assert.equal((await request("PUT", `sponsors/${alice.uid}`, null, sponsor("Alice"))).status, 401);
  assert.equal((await request("PUT", `sponsors/${alice.uid}`, alice, sponsor("Alice"))).status, 200);
  assert.equal((await request("PUT", `sponsors/${alice.uid}`, mallory, sponsor("Mallory"))).status, 401);
  assert.equal((await request("DELETE", `sponsors/${alice.uid}`, mallory)).status, 401);
  assert.equal((await request("PUT", `sponsors/${alice.uid}`, alice, sponsor("Alice Two"))).status, 401, "60 s throttle");
  assert.equal((await request("DELETE", `sponsors/${alice.uid}`, alice)).status, 200);
  const wall = JSON.parse((await request("GET", "sponsors", null)).body) ?? {};
  assert.equal(wall[alice.uid], undefined);
});

test("everything outside ratings and sponsors is closed", async () => {
  const user = await signUp();
  assert.equal((await request("GET", "", null)).status, 401);
  assert.equal((await request("GET", "", user)).status, 401);
  assert.equal((await request("PUT", `sponsorRequests/${user.uid}`, user, { name: "Jane" })).status, 401);
  assert.equal((await request("PUT", "sponsors", user, {})).status, 401);
  assert.equal((await request("PUT", `anything/${user.uid}`, user, { a: 1 })).status, 401);
});
