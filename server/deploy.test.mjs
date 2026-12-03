// server/deploy.sh in a made-up repo, with stand-ins for ssh (which records the host it was asked to reach and
// answers the health check), python3 and node (whose tests pass). What it ships is what server/
// holds, so it goes out only from main with server/ committed, as scripts/release.mjs does for the
// app and the extension; --force ships the tree as it is.
//
//     node --test server        (from the repo root)
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync, execFileSync } from "node:child_process";
import { chmodSync, copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const DEPLOY = new URL("./deploy.sh", import.meta.url).pathname;

const FAKES = {
  ssh: '#!/bin/sh\necho "$1" >> "$CALLS"\ncase "$*" in *"/health"*) printf ok ;; *) cat > /dev/null ;; esac\n',
  python3: '#!/bin/sh\n[ "$*" = "-m unittest server/test_xrnrule_sync.py" ] && exit 0\nexit 2\n',
  node: '#!/bin/sh\n[ "$1" = --test ] && exit 0\nexit 2\n',
};

/** A repo on main with server/ committed, stand-ins on PATH; returns how to run deploy.sh in it. */
function repo() {
  const root = mkdtempSync(join(tmpdir(), "xrnrule-deploy-"));
  const bin = join(root, "bin");
  const tree = join(root, "repo");
  mkdirSync(bin);
  mkdirSync(join(tree, "server", "web"), { recursive: true });
  for (const [name, body] of Object.entries(FAKES)) {
    writeFileSync(join(bin, name), body);
    chmodSync(join(bin, name), 0o755);
  }
  copyFileSync(DEPLOY, join(tree, "server", "deploy.sh"));
  writeFileSync(join(tree, "server", "xrnrule-sync.py"), "print('server')\n");
  writeFileSync(join(tree, "server", "web", "index.html"), "<!doctype html>status\n");
  writeFileSync(join(tree, "README.md"), "readme\n");
  const git = (...args) => execFileSync("git", ["-C", tree, "-c", "user.name=t", "-c", "user.email=t@example.invalid",
    "-c", "commit.gpgsign=false", ...args], { encoding: "utf8" });
  git("init", "-q", "-b", "main");
  git("add", ".");
  git("commit", "-q", "-m", "start");
  const calls = join(root, "calls");
  const deploy = (...args) => {
    rmSync(calls, { force: true });
    const run = spawnSync("sh", [join(tree, "server", "deploy.sh"), ...args], {
      encoding: "utf8",
      env: { ...process.env, PATH: `${bin}:${process.env.PATH}`, CALLS: calls },
    });
    return { status: run.status, err: run.stderr, ssh: existsSync(calls) ? readFileSync(calls, "utf8").trim().split("\n") : [] };
  };
  return { tree, git, deploy, done: () => rmSync(root, { recursive: true, force: true }) };
}

test("deploy.sh ships server/ only as main has it committed, unless told --force", () => {
  // It shipped whatever server/ held: a branch's change, or one not even committed, went live
  // ahead of its review, and nothing said which commit was running.
  const r = repo();
  try {
    let run = r.deploy("phone.example");
    assert.equal(run.status, 0, run.err);
    assert.ok(run.ssh.length >= 2 && run.ssh.every((c) => c === "phone.example"), run.ssh.join("\n"));

    writeFileSync(join(r.tree, "server", "xrnrule-sync.py"), "print('changed')\n");
    run = r.deploy("phone.example");
    assert.equal(run.status, 1);
    assert.match(run.err, /not committed/);
    assert.match(run.err, /xrnrule-sync\.py/);
    assert.deepEqual(run.ssh, [], "nothing sent");
    r.git("checkout", "-q", "--", "server/xrnrule-sync.py");

    writeFileSync(join(r.tree, "server", "web", "extra.js"), "// a file not added\n");
    run = r.deploy("phone.example");
    assert.equal(run.status, 1, "a file not added would go out with web/");
    assert.match(run.err, /extra\.js/);
    rmSync(join(r.tree, "server", "web", "extra.js"));

    writeFileSync(join(r.tree, "README.md"), "edited\n");
    assert.equal(r.deploy("phone.example").status, 0, "a change outside server/ ships nothing");

    r.git("checkout", "-q", "-b", "fix/something");
    run = r.deploy("phone.example");
    assert.equal(run.status, 1);
    assert.match(run.err, /on fix\/something, not main/);
    assert.deepEqual(run.ssh, []);

    run = r.deploy("--force", "phone.example");
    assert.equal(run.status, 0, run.err);
    assert.ok(run.ssh.every((c) => c === "phone.example"), "the host still comes after --force");
    run = r.deploy("--force");
    assert.ok(run.ssh.length && run.ssh.every((c) => c === "homeserver"), "and defaults as before");
  } finally {
    r.done();
  }
});
