These private keys are **test-only fixtures**, generated with `ssh-keygen` for parser tests.
Never use them to authenticate to a real server. `ed25519_encrypted` uses the public test
passphrase `testpass`; the other keys have no passphrase. The unencrypted Ed25519 fixture
and its public line are also copied into `app/src/androidTest/assets/` for the import/signing test.
