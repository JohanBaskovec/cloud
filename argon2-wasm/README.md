# argon2-wasm

Argon2id for the browser: RustCrypto's `argon2` crate compiled to WebAssembly,
with a tiny C-like interface (`alloc`, `argon2id`, `dealloc`) so no generated
JavaScript glue is needed. `common/static/argon2-worker.js` runs it.

Rebuild after changing it (or to update the crate):

    rustup target add wasm32-unknown-unknown   # once
    cargo build --release --target wasm32-unknown-unknown
    cp target/wasm32-unknown-unknown/release/argon2_wasm.wasm ../common/static/argon2.wasm

It was checked against the reference implementation (Debian's `argon2`
command, by the Argon2 authors):

    echo -n "correct horse battery" | argon2 somesaltsomesalt -id -m 16 -t 3 -p 1 -l 32 -r
    # d40b188d54488f1dcaf41e6e41e9e598694dbbe0d9c6cb1f27d568295e38a08a
