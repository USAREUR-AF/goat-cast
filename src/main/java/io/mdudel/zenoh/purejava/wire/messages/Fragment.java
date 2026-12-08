/*
 * Copyright 2026 the java-zenoh-publisher-pure contributors.
 * Licensed under the Apache License, Version 2.0. See LICENSE.
 * Clean-room pure-Java implementation of the Eclipse Zenoh 1.x wire protocol.
 */
package io.mdudel.zenoh.purejava.wire.messages;

import io.mdudel.zenoh.purejava.wire.Extension;
import io.mdudel.zenoh.purejava.wire.RBuf;
import io.mdudel.zenoh.purejava.wire.WBuf;

import java.util.List;

/**
 * The Zenoh transport-level FRAGMENT message ({@code ID = 0x06}), used to split
 * serialized network messages larger than the {@code u16} batch limit (65,535 bytes)
 * across sequential transport batches and reassemble them into a single atomic
 * network message on the receiver.
 *
 * <p>Wire layout (from {@code commons/zenoh-protocol/src/transport/fragment.rs}):</p>
 * <pre>
 *  7 6 5 4 3 2 1 0
 * +-+-+-+-+-+-+-+-+
 * |Z|M|R| FRAGMENT|    header byte: id=0x06 | R (0x20) | M (0x40) | Z (0x80)
 * +-+-+-+---------+
 * %    seq num    %    varint TransportSn (increments by 1 per fragment)
 * +---------------+
 * ~  [FragExts]   ~    if Z=1: extension chain (QoS=0x01, First=0x02, Drop=0x03)
 * +---------------+
 * ~     [u8]      ~    raw slice of the serialized NetworkMessage
 * +---------------+
 * </pre>
 */
public record Fragment(
        long            sn,
        boolean         reliable,
        boolean         more,
        List<Extension> extensions,
        byte[]          payload) {

    /** Transport-message id byte for FRAGMENT. */
    public static final int ID     = 0x06;
    /** R flag: 1 = reliable channel, 0 = best-effort. */
    public static final int FLAG_R = 0x20;
    /** M flag: 1 = more fragments follow, 0 = final fragment of this message. */
    public static final int FLAG_M = 0x40;
    /** Z flag: 1 = extension chain follows. */
    public static final int FLAG_Z = 0x80;

    /** Optional FragExts QoS extension ID (Z64, mandatory=true). */
    public static final int EXT_QOS_ID   = 0x01;
    /** Optional FragExts First-fragment marker extension ID (Unit, mandatory=false). */
    public static final int EXT_FIRST_ID = 0x02;
    /** Optional FragExts Drop-remaining marker extension ID (Unit, mandatory=false). */
    public static final int EXT_DROP_ID  = 0x03;

    public Fragment {
        if (sn < 0) {
            throw new IllegalArgumentException("sn must be non-negative (unsigned varint): " + sn);
        }
        extensions = extensions == null ? List.of() : List.copyOf(extensions);
        payload    = payload    == null ? new byte[0] : payload.clone();
    }

    public boolean hasFirstMarker() {
        for (Extension ext : extensions) {
            if (ext.id() == EXT_FIRST_ID) return true;
        }
        return false;
    }

    public boolean hasDropMarker() {
        for (Extension ext : extensions) {
            if (ext.id() == EXT_DROP_ID) return true;
        }
        return false;
    }

    /** Encode this Fragment to bytes (no outer 16-bit stream length prefix). */
    public byte[] encode() {
        boolean z = !extensions.isEmpty();
        WBuf w = new WBuf(payload.length + 16);
        int header = ID
                | (reliable ? FLAG_R : 0)
                | (more ? FLAG_M : 0)
                | (z ? FLAG_Z : 0);
        w.u8(header);
        w.varInt(sn);
        if (z) {
            Extension.writeAll(extensions, w);
        }
        w.bytes(payload);
        return w.toByteArray();
    }

    /** Parse a Fragment from bytes; all bytes after the header/extensions form the fragment slice. */
    public static Fragment decode(byte[] data) {
        RBuf r = new RBuf(data);
        int header = r.u8();
        int id = header & 0x1F;
        if (id != ID) {
            throw new IllegalArgumentException(
                    "Fragment.decode: expected id 0x" + Integer.toHexString(ID)
                            + " got 0x" + Integer.toHexString(id));
        }
        boolean reliable = (header & FLAG_R) != 0;
        boolean more     = (header & FLAG_M) != 0;
        boolean hasZ     = (header & FLAG_Z) != 0;
        long sn = r.varInt();
        List<Extension> exts = hasZ ? Extension.readAll(r) : List.of();
        byte[] slice = r.bytes(r.remaining());
        return new Fragment(sn, reliable, more, exts, slice);
    }

    @Override
    public String toString() {
        return "Fragment{sn=" + sn
                + ", channel=" + (reliable ? "RELIABLE" : "BEST_EFFORT")
                + ", more=" + more
                + ", extensions=" + extensions.size()
                + ", payload=" + payload.length + "B}";
    }
}
