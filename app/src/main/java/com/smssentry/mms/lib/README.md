# Vendored AOSP MMS PDU library

Source: https://android.googlesource.com/platform/packages/apps/Messaging
Path:   src/com/android/messaging/mmslib (commit de315b762312dd1a5d2bbd16e62ef2bd123f61e5, 2025-02-26)
License: Apache-2.0 (headers kept in every file)

Local changes:
- Package renamed com.android.messaging.mmslib -> com.smssentry.mms.lib
- PduParser: 3 ContentType.MMS_MULTIPART_* constants inlined as string literals
- Not vendored: PduPersister, Downloads, SqliteWrapper, util/* (DRM, cache). Persistence is
  done by com.smssentry.mms.MmsStore against the public Telephony.Mms provider.

Upstream receives no automatic updates here. Re-diff against upstream when touching this code.
