# ADR 0004: Protection of local audio recordings in the MVP

- Status: accepted
- Scope: watch and phone

## Context

The watch records audio without the phone, and the phone stores received segments without internet. Additional app-level encryption increases the complexity of key management and queue recovery. Recordings are private; internal storage and system encryption reduce the risk of data extraction from a locked device but do not eliminate all threats.

## Decision

- Store audio and queue metadata only in the internal directory of the respective app on the watch and phone. Do not place them in external or shared storage.
- Exclude this data from Android backup and transfer mechanisms, including data extraction rules on supported OS versions. Do not include audio or transcription text in diagnostic logs.
- In the MVP, do not add separate app-level AES file encryption. For testing, use a configured device lock and verify that the queue is accessible after a reboot and subsequent unlock.

## Consequences

- Access to an unlocked or compromised device is not ruled out. System encryption is not end-to-end encryption; the cloud STT receives data for processing over a separate secure channel.
- After a reboot, files in credential-protected storage may become accessible to the app only after the first unlock. Recording and synchronization are not promised before that point.
- Deleting a file does not guarantee physical erasure of its blocks from flash memory. Retention and deletion on the cloud providers' side require a separate decision.

## Verification

- Audio files are not visible to other regular apps and are not created in external or shared storage.
- Backup and transfer do not include audio and the queue on both target Android versions; the corresponding rules are verified on built apps.
- After a reboot and unlock, the stored queue is restored and can be synchronized.
- App logs contain no audio bytes and no recognized speech text.
