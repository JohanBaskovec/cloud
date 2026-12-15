// Argon2id in a worker, so the page stays responsive while it runs (about a
// second). argon2.wasm is built from argon2-wasm/ (RustCrypto's argon2 crate).
// One message in, one out; e2ee.js starts a new worker each time and ends it,
// which also frees the module's memory (64 MiB).
//
//   in:  { password: Uint8Array, salt: Uint8Array, m: KiB, t: passes, p: lanes }
//   out: { result: Uint8Array(32) } or { error: string }

onmessage = async ({ data: { password, salt, m, t, p } }) => {
  try {
    const { instance } = await WebAssembly.instantiateStreaming(fetch("/argon2.wasm"), {});
    const wasm = instance.exports;
    const memory = () => new Uint8Array(wasm.memory.buffer); // the buffer changes when memory grows
    const copyIn = (bytes) => {
      const at = wasm.alloc(bytes.length);
      memory().set(bytes, at);
      return at;
    };
    const pw = copyIn(password);
    const sa = copyIn(salt);
    const out = wasm.alloc(32);
    const status = wasm.argon2id(pw, password.length, sa, salt.length, m, t, p, out, 32);
    const result = memory().slice(out, out + 32);
    memory().fill(0, pw, pw + password.length); // don't leave the password around
    memory().fill(0, out, out + 32);
    wasm.dealloc(pw, password.length);
    wasm.dealloc(sa, salt.length);
    wasm.dealloc(out, 32);
    password.fill(0);
    if (status !== 0) throw new Error(`Argon2 failed (code ${status})`);
    postMessage({ result }, [result.buffer]);
  } catch (err) {
    postMessage({ error: String(err?.message ?? err) });
  }
};
