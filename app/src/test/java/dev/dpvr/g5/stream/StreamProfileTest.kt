package dev.dpvr.g5.stream

import dev.dpvr.g5.core.StreamProfile
import dev.dpvr.g5.core.StreamProtocol
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamProfileTest {

    @Test
    fun rtmpAppendsStreamKey() {
        val p = StreamProfile("a", StreamProtocol.RTMP, "rtmp://host/live/", "key")
        assertEquals("rtmp://host/live/key", p.endpoint())
    }

    @Test
    fun rtmpWithoutKeyUsesUrlAsIs() {
        val p = StreamProfile("a", StreamProtocol.RTMP, "rtmps://host:443/live/key", "")
        assertEquals("rtmps://host:443/live/key", p.endpoint())
    }

    @Test
    fun srtUsesStreamIdQuery() {
        val p = StreamProfile("b", StreamProtocol.SRT, "srt://host:9000", "abc")
        assertEquals("srt://host:9000?streamid=abc", p.endpoint())
    }

    @Test
    fun srtKeepsExistingQuery() {
        val p = StreamProfile("b", StreamProtocol.SRT, "srt://host:9000?latency=200", "abc")
        assertEquals("srt://host:9000?latency=200&streamid=abc", p.endpoint())
    }

    @Test
    fun rtspPushAppendsKeyToPath() {
        val p = StreamProfile("c", StreamProtocol.RTSP, "rtsp://host:8554/live", "k")
        assertEquals("rtsp://host:8554/live/k", p.endpoint())
    }
}
