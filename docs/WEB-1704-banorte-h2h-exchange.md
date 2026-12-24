# WEB-1704 BE-02: Banorte host-to-host file exchange

This module turns an authorized treasury batch into one signed and encrypted file for Banorte, and
receives, verifies and records the bank's response files. It has no REST endpoints, opens no
network connection and posts no accounting entry.

## What works today

| Part | State |
|---|---|
| Folder exchange, encryption, signatures, file history, retries, recovery | Implemented and tested with synthetic keys and data |
| Bank layouts | **None is included.** The official *H2H File Layout Dictionary* was not available, so no position, code or file name was assumed |
| Source of batches | **Not connected.** The treasury domain (BE-01) is a separate change; see [Connecting the treasury domain](#connecting-the-treasury-domain) |
| Module | **Off** unless `fineract.module.banorte-h2h.enabled=true` |

With this change alone nothing can be sent: every request is refused with `TREASURY_UNAVAILABLE`,
and after BE-01 is connected with `LAYOUT_NOT_AVAILABLE`, until a layout is added. In a production
profile a layout is also refused until it is marked as certified by the bank.

Payroll (`nomina`, prefix `NI`) is refused in both directions, and batches of any channel other than
`BANORTE`, such as STP, are refused.

## Sending

`OutboundFileService.send(profile, batchReference, correlationId)` requires the permission
`PROCESS_TREASURY_BATCH`. Each step commits before the next one starts.

| Status | Meaning |
|---|---|
| `GENERATED` | The batch passed every check, and its file was written, read back and compared with it. Only the checksum is kept |
| `ENCRYPTED` | Signed, encrypted and staged in `interno/cifrados`, where the bank cannot see it |
| `PUBLISHING` | Treasury was told that transmission is starting. Committed before the bank can see anything |
| `PUBLISHED` | The file was moved to `envio`, or the bank answered it |
| `OUTCOME_UNKNOWN` | The process stopped while publishing and the file is no longer there: the bank may have it |
| `FAILED` | Given up, and proven never to have been readable by the bank |

- **No file is sent twice.** A batch has one file for ever, and that file has one staged copy.
  Publishing renames that copy, and withdrawing renames it elsewhere, so only one can happen.
- **`OUTCOME_UNKNOWN` is never retried.** It becomes `PUBLISHED` when a response names the file.
  Otherwise a person must ask the bank. A crash during a withdrawal also ends here, on purpose.
- **Plain content is never stored.** It is written again for encryption and must match its checksum.
  If the batch changed, the file fails with `BATCH_CONTENT_CHANGED`.
- **Failures outside the file are retried** after 1, 2, 4… minutes, at most an hour apart, up to
  `max-attempts`. Then the file is withdrawn and treasury is told `NOT_PUBLISHED`. A correction needs
  a new batch.

`OutboundFileService.resume(profile)` continues interrupted files and due retries.

## Receiving

`InboundFileService.collect(profile)` handles every file in `recepcion` that has not changed for
`quiet-period`. The type comes from the extension: `RTP`, `ERR`, `RES`, `RE2`, `RE3`, `SYM`, `CEP`
or `MT942`, optionally followed by `.pgp`, `.gpg` or `.asc`.

1. The original is stored before it is opened.
2. It is decrypted, and its integrity and the bank's signature are verified as configured.
3. The layout reads it. The file is archived with all its records, or set aside with none.
4. It is removed from `recepcion` only then.

Every record is kept with one outcome: `MATCHED`, `DUPLICATE` (the same answer arrived before),
`MISMATCHED` (our reference, another amount or currency) or `UNMATCHED`. An unknown result code is
kept as `UNRECOGNIZED`. **No outcome means that money moved.** Even a record that the bank reports as
applied changes no payment, settlement or accounting status here.

| Folder under `interno/errores` | Contents |
|---|---|
| `descifrado` | Damaged, not encrypted, not signed by the bank, or our keys could not be used |
| `layout` | Unknown type, no layout, or content that does not follow its layout |
| `rechazados` | Payroll, links, unsafe names, files over the size limit |

`InboundFileService.reprocess(profile, fileId)` repeats a file whose cause was outside it, such as a
missing key or layout. A file that failed verification can never be forced through.

## Configuration

Settings are Spring Boot properties, for example in `SPRING_APPLICATION_JSON` or an additional
configuration file. Whatever the bank decides has no default, and startup fails if it is missing.

```yaml
fineract:
  module:
    banorte-h2h:
      enabled: true
      profiles:
        banorte-test:                     # a-z, 0-9 and -
          tenant: default                 # the only tenant that may use it
          environment: test               # production accepts only certified layouts
          root: /srv/banorte-h2h
          configuration-version: "2026-12-01"   # stored with every file
          services: [proveedores]         # contracted services; none is assumed
          max-file-bytes: 10485760        # default 10 MiB
          quiet-period: 1m                # default 1 minute
          max-attempts: 5                 # default 5
          crypto:
            cipher: aes256                # aes128, aes192, aes256
            hash: sha256                  # sha256, sha384, sha512
            sign-outbound: true
            armored: false
            bank-keys:
              - file: /etc/banorte-h2h/bank.asc
                fingerprint: "<full fingerprint>"
            institution-keys:
              - file: /etc/banorte-h2h/institution.asc
                fingerprint: "<full fingerprint>"
                passphrase-file: /etc/banorte-h2h/institution.pass
          responses:
            res:
              protection: signed-and-encrypted   # encrypted, or none if the bank documents it
              layout-version: "<version>"
```

The algorithms above are examples, not requirements confirmed by Banorte. Two profiles cannot share
or nest their folders. Responses whose type is not configured are set aside.

## Deployment

**Libraries.** The Fineract image contains no Bouncy Castle library. Put `bcpg-jdk18on`,
`bcprov-jdk18on` and `bcutil-jdk18on`, all in version 1.83, next to the plugin. They are not needed
while the module is off.

**Folders.** They must exist and are checked on every use. The example uses `fineract` for the user
that runs Fineract, and the bank-facing user `bnt_sftp` and group `bnth2h` of the specification.

```bash
groupadd bnth2h
usermod -aG bnth2h fineract
install -d -o root     -g root     -m 0755 /srv/banorte-h2h
install -d -o fineract -g bnth2h   -m 0770 /srv/banorte-h2h/envio /srv/banorte-h2h/recepcion
install -d -o fineract -g fineract -m 0700 /srv/banorte-h2h/interno
```

- All folders must be on one filesystem, because files are published by renaming them.
- `interno` must be `0700`. **This differs from the specification**, which gives `interno`,
  `historico` and `logs` mode `750` in the group of the bank-facing user, and so would let that user
  read internal files. Here `historico` and `errores` are inside `interno`.
- Files left by the bank must be readable by the group: use `internal-sftp -u 0027` for its user.
- Confine the bank-facing user to `/srv/banorte-h2h` with `ChrootDirectory`, without a shell or
  forwarding.
- Every node that runs Fineract must see the same folders. Otherwise run the exchange on one node.

**Server.** The specification asks for a dedicated server compatible with AWS Mexico: 12 GB of RAM,
256 GB of disk, 10 Mbps, a public IP address and certificates, with Conexión Banorte 7.0. That
software belongs to the bank. It is not included here, and this module only shares folders with it.

## Keys

- Key and passphrase files must belong to the `fineract` user with mode `0600`. A bank key may be
  readable by others, but not writable.
- Confirm every fingerprint with its owner by another channel. A key file with another fingerprint is
  refused, and so are expired and revoked keys.
- **To rotate the bank's key**, put the new one first and keep the old one second. The first encrypts
  and all of them are accepted as signers. Remove the old one after the bank's last file with it.
- **To rotate our key**, do the same in `institution-keys`. The first signs and all of them decrypt.
- Change `configuration-version` with every rotation and restart Fineract.

## Operation

- **Schedule.** Nothing runs by itself. `resume` and `collect` are meant for the scheduler of a later
  change, which must set the tenant and a user with `PROCESS_TREASURY_BATCH`. Repeated and
  simultaneous runs are safe.
- **Needs a person:** `OUTCOME_UNKNOWN`, `FAILED` and `QUARANTINED` files, and records that are
  `MISMATCHED`, `UNMATCHED` or `UNRECOGNIZED`.
- **History.** `m_banorte_h2h_file_event` records every status change, retry and repeated file with
  its user, time and correlation id. Tables and logs hold no content, account data or keys. Response
  records do hold references and amounts.
- **Retention.** Nothing in `interno/historico` or `interno/errores` is deleted. The institution must
  define how long to keep these files. Bank files are stored as they arrived, so a type configured
  with `protection: none` is stored unencrypted.

## Connecting the treasury domain

The exchange reads batches through the interface `TreasuryBatches`. Once BE-01 is merged, one Spring
bean must implement it:

| Method | With BE-01 |
|---|---|
| `find` | Batch, lines, and the content hash of the authorization in force |
| `handOffStarting` | `advance` to `TRANSMITTING`; a refusal must become `BATCH_NOT_AUTHORIZED` |
| `handOffFinished` | `advance` to `TRANSMITTED`, `FAILED` or `UNCERTAIN` |

Both hand-off methods join the caller's transaction and must accept repeated calls.

## Adding a layout

Implement `OutboundLayout` or `ResponseLayout` as a Spring bean, from the bank's document.
`FixedWidthFile` covers fixed-width files: it refuses values that do not fit instead of cutting or
rounding them, and checks counts and totals. Set `assurance()` to `DOCUMENTED`, and to `CERTIFIED`
only after the bank approves test files. Add the bank's own sample files as test fixtures.

The layouts in `src/test` are made up. They must not be used as a reference.

## To confirm with Banorte

1. The official layouts, result codes, character set and line endings of each contracted service.
2. The file names. The specification uses prefix `PS` for service payments and its mock-ups use `PC`.
   It also names statements both `.SYM` and `SM….TXT`; the second form is not recognized here.
3. Which side connects. One diagram shows our client polling a Banorte SFTP server, and the folder
   section shows Banorte fetching from our folders. Only the second is implemented. The first needs
   another `ExchangeTransport`, with strict host key verification.
4. The encryption and signature standard, algorithms, key sizes, ASCII armor, and the protection of
   each response type. OpenPGP was chosen because the specification asks for `.pgp` files.
5. Whether files can be sent again after an unknown outcome, and how the bank detects duplicates.
6. The test environment, certificates, CECOBAN certification and Conexión Banorte 7.0 certification.
   None has been started by this change.
