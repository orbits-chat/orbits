# E2EE devices: adding, removing and verifying them

Status: **implemented** (requested by the web client). Extends [design.md](design.md) D7.
API: `PublishIdentityKey`, `ListUserDevices`, `RequestJoin` and the pushes `DeviceAdded`, `DeviceRemoved`,
`JoinRequested` in [frame.proto](../proto/orbits/v1/frame.proto). Tests: `E2eeDevicesTest`; end to end with real MLS
clients: steps 6 and 7 of [examples/e2ee](../examples/e2ee/demo.mjs).

Differences from the request below:

- `DeviceAdded` and `DeviceRemoved` are published right after the commit, not through the outbox. The state they
  describe (devices, keys, deleted KeyPackages and Welcomes) is committed first, and a client that missed a push
  (offline, or the server restarted) catches up with `ListUserDevices` after `Auth`, as 4.2 already says. All
  sign-outs go through one function (`endSessions`), so none can skip it.
- `JoinRequested` goes to every member's devices, the requesting user's other devices included; the requesting
  device ignores its own.
- `signature_key` takes 1 to 256 bytes, so suites other than Ed25519 fit.
- Account deletion sends no `DeviceRemoved`: the account has already left every conversation (Membership events),
  which is the signal to remove all its leaves.

MLS members are devices (D7). Today the server can put a device into a group it already knows about (KeyPackages,
`SubmitCommit` with a Welcome), but nothing tells the other members **that a device appeared or went away**, and
nothing lets clients check **whose key they are adding**. This document lists what is missing, what clients do
without it, and the server changes requested.

## 1. What works today

| Piece | Where | Used for |
|---|---|---|
| KeyPackages per device, one per claim, then the last-resort one | `ClaimKeyPackages`, `MlsService.claim` | Adding a device to a group |
| One commit per epoch, Welcome mailbox per device, re-sent after every `Auth` until acknowledged | `SubmitCommit`, `MlsWelcome`, `AckWelcomes` | A device joins a group it was added to |
| The caller's own devices | `GET /v1/devices` | A user's old device can notice their new one |

## 2. What is missing

1. **No way to see another user's devices without consuming their KeyPackages.** `ClaimKeyPackages` is the only
   view of someone's devices, and it deletes one KeyPackage per device per call. Clients cannot use it to check
   whether a member's device set changed.
2. **No signal to other members when a device is added or removed.** `NEW_DEVICE` (Notifier, kind D1) is a push to
   the account owner only. After a logout, `DELETE /v1/devices/{id}`, a password change or a suspension, the
   device's leaves stay in every MLS group: nobody is told to commit the removal (D7 says clients must, but they
   cannot know). The removed device keeps receiving ciphertext it can still decrypt until someone commits.
3. **A device that is not in a group cannot ask to be added.** It cannot send to the conversation (the server
   refuses plaintext, and it has no key for ciphertext), so a new device, or one whose MLS state was lost, waits
   for something nobody knows to do.
4. **No identity key per device.** Each KeyPackage carries a signature key, but nothing says which key belongs to
   which device for longer than one KeyPackage. Clients that want safety numbers (below) need one stable public key
   per device that others can read before that device is in any group.

## 3. What clients do without server changes (PWA, now)

- **Safety numbers.** For each user, the client derives a number from the identity keys of that user's devices it
  sees in the MLS tree (sorted, hashed, shown as 60 digits and a QR code, like Signal). Two people compare their
  numbers in person or on a call. A changed number shows "<name>'s security number changed".
- **Linking your own new device.** The new device shows its safety number and "approve this device on one of your
  other devices". An old device of the same user notices it through `GET /v1/devices` (polled on connect), the
  user compares the numbers on both screens, and the old device commits an Add of the new device to every E2EE
  conversation the user is in.
- **Limits that only the server can lift:**
  - a user without an old device (phone lost, signed out everywhere) can never read their E2EE conversations again,
    because other members never learn about the new device;
  - revoked devices are never removed from groups;
  - linking consumes a KeyPackage from each of the user's other devices (claim works per user, not per device).

## 4. Requested server changes

All additive within `orbits.v1` (D3).

### 4.1 Device list with identity keys

```proto
// From the calling device, once. Replaces nothing: a device has one identity key for its whole life.
message PublishIdentityKey {
  bytes signature_key = 1;   // the MLS signature public key this device uses in every KeyPackage (Ed25519, 32 bytes)
}

// WebSocket op and POST /v1/rpc. Users sharing a workspace with the caller, same rule as ClaimKeyPackages.
message ListUserDevices {
  repeated int64 user_ids = 1;  // at most 100
}

message UserDevices {
  repeated UserDevice devices = 1;
  message UserDevice {
    int64 user_id = 1;
    int64 device_id = 2;
    int64 created_at = 3;
    bytes signature_key = 4;     // empty until the device published one
    uint32 key_packages = 5;     // fresh KeyPackages left (0: only the last-resort one, or none)
  }
}
```

- Only devices with a live session are listed, as in `claim`.
- Nothing is consumed. Clients compare this list with the leaves of their groups.
- `PublishIdentityKey` is refused if the device already has a different key (`INVALID`): a device's identity
  never changes; a reinstall is a new device.
- Storage: one nullable `signature_key` column on `devices`.

### 4.2 Device pushes

```proto
// To the user's other devices and to every member of an E2EE conversation the user is in.
message DeviceAdded {
  int64 user_id = 1;
  int64 device_id = 2;
  bytes signature_key = 3;
}

message DeviceRemoved {
  int64 user_id = 1;
  int64 device_id = 2;
}
```

- `DeviceAdded`: when a device publishes its identity key (so only E2EE-capable devices count, not every login).
- `DeviceRemoved`: on logout, `DELETE /v1/devices/{id}`, password change or reset (other devices), suspension,
  account deletion, and session idle expiry. The device's KeyPackages and pending Welcomes are deleted in the same
  transaction.
- Both are written as outbox jobs in the change's transaction, so a crash cannot skip them (see "Notification
  triggers other than events" in [status.md](status.md)).
- Clients that were offline catch up through 4.1 (`ListUserDevices` after `Auth`), so the pushes need no replay.

### 4.3 Join requests

```proto
// From a device of a conversation member that is not in the MLS group (new, or lost its state).
message RequestJoin {
  int64 conversation_id = 1;
}

// Pushed to the conversation's other members' devices; kept and re-sent after Auth (like MlsWelcome) until a
// commit with a Welcome for that device is accepted, or the device is removed.
message JoinRequested {
  int64 conversation_id = 1;
  int64 user_id = 2;
  int64 device_id = 3;
}
```

- The server checks that the caller is a conversation member. It cannot check MLS membership; a request from a
  device already in the group is harmless (clients ignore it after looking at their tree).
- Cleared automatically when `SubmitCommit` carries this device in `welcome_device_ids`.
- Rate-limited like other writes.

### 4.4 Who acts (client rule, documented in client-guide.md section 13)

For `DeviceAdded`, `JoinRequested` and `DeviceRemoved`, the member device that acts is: a device of the same user
if one is online, otherwise the online member with the lowest user id. Races end in `EPOCH_CONFLICT`, which already
works. Before adding a device of **another** user, clients show that user's new safety number and ask first; the
server does not take part in verification.

## 5. Acceptance

New cases in `E2eeTest`:

1. `ListUserDevices` lists a member's devices with their identity keys and consumes no KeyPackage.
2. `PublishIdentityKey` twice with different keys is refused.
3. Logging in on a new device and publishing an identity key pushes `DeviceAdded` to the user's other devices and to
   the members of their E2EE conversations, and to nobody else.
4. Logout, device deletion, password change and suspension push `DeviceRemoved` and delete the device's KeyPackages
   and Welcomes.
5. `RequestJoin` from a non-member is refused; from a member it reaches the other members, is re-sent after `Auth`,
   and stops after a `SubmitCommit` with a Welcome for that device.
6. `examples/e2ee`: a third device of bob joins an existing conversation through `RequestJoin` → Add commit →
   Welcome, then reads new messages; after `DELETE /v1/devices/{id}`, alice commits the removal on `DeviceRemoved`.

## 6. Client changes this needs anyway

- A stable signature key per device: KeyPackages must all use the device's identity key
  (`generateKeyPackageWithKey` in ts-mls), not a fresh key each time. The PWA does not do this yet.
- Credentials as `u:<user_id>:d:<device_id>`, checked against `ListUserDevices` (user, device and key must match)
  in the MLS authentication service instead of `unsafeTestingAuthenticationService`.
