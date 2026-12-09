package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.session.*

/** D14 fixed little-endian command layouts; no speculative firmware TLV. */
object XalgoSessionMarkCodec {
    private fun checkId(id: Long) { require(id in 1..0xffffffffL) }
    private fun ts(ts: Long) { require(ts in 0..0xffffffffL) }
    fun start(r: MarkStartRequest): ByteArray {
        checkId(r.ringSessionId); ts(r.userStartTsS)
        require(r.kind != SessionKind.OTHER)
        require(r.maxDurationMin in 0..(if(r.kind == SessionKind.SLEEP) 840 else 360))
        require(r.kind == SessionKind.EXERCISE || ((r.activityTypeId ?: 0) == 0 && (r.catalogVersion ?: 0) == 0))
        require((r.activityTypeId ?: 0) in 0..65535 && (r.catalogVersion ?: 0) in 0..255)
        return LeWriter(16).u32(r.ringSessionId).u8(r.kind.ordinal+1).u8(0)
            .u16(r.activityTypeId ?: 0).u8(r.catalogVersion ?: 0).u16(r.maxDurationMin)
            .u32(r.userStartTsS).u8(if(r.retro) 1 else 0).toByteArray()
    }
    fun end(r: MarkEndRequest): ByteArray {
        checkId(r.ringSessionId); ts(r.userEndTsS); require(r.reason in 0..1)
        return LeWriter(9).u32(r.ringSessionId).u32(r.userEndTsS).u8(if(r.reason == 1) 5 else 0).toByteArray()
    }
    fun backfill(r: MarkBackfillRequest): ByteArray {
        checkId(r.ringSessionId); ts(r.userTsS); require(r.kind != SessionKind.OTHER)
        val mark = when(r.markKind) { RingMarkKind.START, RingMarkKind.BACKFILL_START -> 1; else -> 2 }
        return LeWriter(13).u32(r.ringSessionId).u8(mark).u8(r.kind.ordinal+1)
            .u16(r.activityTypeId ?: 0).u32(r.userTsS).u8(0).toByteArray()
    }
    fun extend(id: Long, minutes: Int): ByteArray {
        checkId(id); require(minutes in 1..840)
        return LeWriter(6).u32(id).u16(minutes).toByteArray()
    }
    private fun check(b: ByteArray, size: Int) { if(b.size != size) throw RingException(SyncError.PROTOCOL_ERROR) }
    fun startReply(b: ByteArray, expected: Long): MarkResult {
        check(b,20); if(b.u8(0)!=0)return MarkResult.Rejected(b.u8(0))
        if(b.u32(1)!=expected || b.u64(12)==0L || b.u8(11)>100 || b.u16(9) !in 1..840)throw RingException(SyncError.PROTOCOL_ERROR)
        return MarkResult.Acked(b.u32(5),b.u64(12).takeIf{it!=0L},b.u8(11),b.u16(9))
    }
    fun endReply(b: ByteArray, expected: Long): MarkResult {
        check(b,17);if(b.u8(0)!=0)return MarkResult.Rejected(b.u8(0))
        if(b.u32(1)!=expected || b.u64(9)==0L)throw RingException(SyncError.PROTOCOL_ERROR)
        return MarkResult.Acked(b.u32(5),b.u64(9).takeIf{it!=0L},null)
    }
    fun backfillReply(b: ByteArray): MarkResult {
        check(b,9);if(b.u8(0)!=0)return MarkResult.Rejected(b.u8(0))
        if(b.u64(1)==0L)throw RingException(SyncError.PROTOCOL_ERROR)
        return MarkResult.Acked(0,b.u64(1),null)
    }
    fun extendReply(b: ByteArray): MarkResult {
        check(b,5);if(b.u8(0)!=0)return MarkResult.Rejected(b.u8(0))
        return MarkResult.Acked(0,null,null,b.u16(1))
    }
    fun queryReply(b: ByteArray): RingSessionQuery {
        check(b,29);if(b.u8(0)!in 0..1)throw RingException(SyncError.PROTOCOL_ERROR)
        if(b.u8(0)==0)return RingSessionQuery(false,null,null,null)
        return RingSessionQuery(true,b.u32(1).takeIf{it!=0L},
            SessionKind.entries.getOrNull(b.u8(5)-1),b.u16(19))
    }
    fun history(b: ByteArray, deviceId: Long, seq: Long): RingSessionMarkRecord {
        check(b,18)
        val mark = RingMarkKind.entries.getOrNull(b.u8(4)-1) ?: throw RingException(SyncError.PROTOCOL_ERROR)
        val kind = SessionKind.entries.getOrNull(b.u8(5)-1) ?: throw RingException(SyncError.PROTOCOL_ERROR)
        if(b.u32(8)==0L)throw RingException(SyncError.PROTOCOL_ERROR)
        return RingSessionMarkRecord(deviceId,seq,b.u32(0),mark,kind,b.u32(8),b.u16(6).takeIf{it!=0},b.u32(12).takeIf{it!=0L},b.u8(16),b.u8(17))
    }
}
