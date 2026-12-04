package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Two small media files for the platform players' tests, carried as text so every target's
 * test can write them where its player opens them.
 *
 * Made with ffmpeg:
 * `ffmpeg -f lavfi -i testsrc=size=64x36:rate=10:duration=1 -c:v libx264 -pix_fmt yuv420p
 * -profile:v baseline -movflags +faststart clip.mp4` (one second of 64 by 36 video, ten
 * frames) and `ffmpeg -f lavfi -i sine=frequency=440:duration=0.5:sample_rate=8000 -ac 1
 * -c:a pcm_u8 tone.wav` (half a second of a 440 Hz tone).
 */
@OptIn(ExperimentalEncodingApi::class)
object MediaFixtures {
    const val CLIP_WIDTH = 64
    const val CLIP_HEIGHT = 36
    const val CLIP_DURATION_MS = 1000L
    const val TONE_DURATION_MS = 500L

    val clip: ByteArray get() = Base64.decode(CLIP)
    val tone: ByteArray get() = Base64.decode(TONE)

    private const val CLIP =
        "AAAAIGZ0eXBpc29tAAACAGlzb21pc28yYXZjMW1wNDEAAANMbW9vdgAAAGxtdmhkAAAAAAAAAAAAAAAAAAAD6AAAA+gAAQAA" +
        "AQAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "AAAAAgAAAnd0cmFrAAAAXHRraGQAAAADAAAAAAAAAAAAAAABAAAAAAAAA+gAAAAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAA" +
        "AAAAAAABAAAAAAAAAAAAAAAAAABAAAAAAEAAAAAkAAAAAAAkZWR0cwAAABxlbHN0AAAAAAAAAAEAAAPoAAAAAAABAAAAAAHv" +
        "bWRpYQAAACBtZGhkAAAAAAAAAAAAAAAAAAAoAAAAKABVxAAAAAAALWhkbHIAAAAAAAAAAHZpZGUAAAAAAAAAAAAAAABWaWRl" +
        "b0hhbmRsZXIAAAABmm1pbmYAAAAUdm1oZAAAAAEAAAAAAAAAAAAAACRkaW5mAAAAHGRyZWYAAAAAAAAAAQAAAAx1cmwgAAAA" +
        "AQAAAVpzdGJsAAAAunN0c2QAAAAAAAAAAQAAAKphdmMxAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAEAAJABIAAAASAAAAAAA" +
        "AAABFExhdmM2My4xLjEwMiBsaWJ4MjY0AAAAAAAAAAAAAAAAGP//AAAAMGF2Y0MBQsAK/+EAGGdCwArZBH+fARAAAAMAEAAA" +
        "AwFA8SJkgAEABWjLg8sgAAAAEHBhc3AAAAABAAAAAQAAABRidHJ0AAAAAAAAPRAAAAAAAAAAGHN0dHMAAAAAAAAAAQAAAAoA" +
        "AAQAAAAAFHN0c3MAAAAAAAAAAQAAAAEAAAAcc3RzYwAAAAAAAAABAAAAAQAAAAoAAAABAAAAPHN0c3oAAAAAAAAAAAAAAAoA" +
        "AAUfAAAAQQAAAFoAAABAAAAAUwAAAFYAAABNAAAARAAAADYAAAA4AAAAFHN0Y28AAAAAAAAAAQAAA3wAAABhdWR0YQAAAFlt" +
        "ZXRhAAAAAAAAACFoZGxyAAAAAAAAAABtZGlyYXBwbAAAAAAAAAAAAAAAACxpbHN0AAAAJKl0b28AAAAcZGF0YQAAAAEAAAAA" +
        "TGF2ZjYzLjEuMTAyAAAACGZyZWUAAAeqbWRhdAAAAnEGBf//bdxF6b3m2Ui3lizYINkj7u94MjY0IC0gY29yZSAxNjUgcjMy" +
        "MjIgYjM1NjA1YSAtIEguMjY0L01QRUctNCBBVkMgY29kZWMgLSBDb3B5bGVmdCAyMDAzLTIwMjUgLSBodHRwOi8vd3d3LnZp" +
        "ZGVvbGFuLm9yZy94MjY0Lmh0bWwgLSBvcHRpb25zOiBjYWJhYz0wIHJlZj0zIGRlYmxvY2s9MTowOjAgYW5hbHlzZT0weDE6" +
        "MHgxMTEgbWU9aGV4IHN1Ym1lPTcgcHN5PTEgcHN5X3JkPTEuMDA6MC4wMCBtaXhlZF9yZWY9MSBtZV9yYW5nZT0xNiBjaHJv" +
        "bWFfbWU9MSB0cmVsbGlzPTEgOHg4ZGN0PTAgY3FtPTAgZGVhZHpvbmU9MjEsMTEgZmFzdF9wc2tpcD0xIGNocm9tYV9xcF9v" +
        "ZmZzZXQ9LTIgdGhyZWFkcz0xIGxvb2thaGVhZF90aHJlYWRzPTEgc2xpY2VkX3RocmVhZHM9MCBucj0wIGRlY2ltYXRlPTEg" +
        "aW50ZXJsYWNlZD0wIGJsdXJheV9jb21wYXQ9MCBjb25zdHJhaW5lZF9pbnRyYT0wIGJmcmFtZXM9MCB3ZWlnaHRwPTAga2V5" +
        "aW50PTI1MCBrZXlpbnRfbWluPTEwIHNjZW5lY3V0PTQwIGludHJhX3JlZnJlc2g9MCByY19sb29rYWhlYWQ9NDAgcmM9Y3Jm" +
        "IG1idHJlZT0xIGNyZj0yMy4wIHFjb21wPTAuNjAgcXBtaW49MCBxcG1heD02OSBxcHN0ZXA9NCBpcF9yYXRpbz0xLjQwIGFx" +
        "PTE6MS4wMACAAAACpmWIhCcMYACxD+5+OEsOVdABcLfgAe2koF/ecFvAAqXfeViFC77g/AciX6YP/goYcIACOtQQAAgHgAwY" +
        "VgBR9BWHB2rqFubM9nkAC8CyXHAXL+AoLKDgthkOIphBwRMIAAIDwAAhB8OADAAEAqGIAAgSAACDpEYOAAIDwAAhocQAAuAA" +
        "IX8HAAECIC+B4aR05wALmp3IHjHAL+wAAB72AFiHMsyuj1UKAAIB3+DLc66373//ABJPaADAVL33794QARCwAGBAACAOAOBw" +
        "ADgAL2uQd3MD7fg/gAWEIvptYymcRJhZBgMrtO03B/DxDXh0gAsGwwsqmCHkepn8guLJnBctU2t+oQABEAEcCwgCADrB3wGo" +
        "gmcEqAQA08nwIgQwfrQVskWBgKRUf+GIcOwHER2lhXyxd4OAjF7LKvV4HECCBBAYAoxxYAgA12ooQEAZNrjAgCABusTgQJGH" +
        "/hgHDsB5sZI8wRtlOZ/xScAAIAMzF7x24HAAEAEAAQEQJCAh6CM0gBgAXdhiAAXAA+p4lCCA32oIQwdNr/+wbDvBZUsDt8AG" +
        "7zMS+3gUqTRnAQsIAAuBzhQQAB4UfzIYACAWtgLD4XQcRtIE4ZQAEBZowxMP/DRxQABAh8UAAnAA3F8kVlh8v/XdcQAAqAAI" +
        "KELgACCiAP1mI7YIDv+/JAgQHuaaArQZ2nxCAHr0gBWQAASADgDrkQwD/0GoAAAgI/FAAEBPxAABAFAAEDCGIAAgoAACHdBN" +
        "xl+Qs5btl/hiH/w1BwEAE/FD8IAgQLAAEI8IAiAACAM2xUtipf77pvvFwAf+GoAGMpZnokd//v+m8G9/oahQYYAAAgIeEAAR" +
        "AAOKFgggACAuACKmh8AAQA4s8OWAAIAdzBGOpSh+nkAAUgxpAABMQADLnAAAAD1BmjhOXhgg15V4sMs+DdSyoS1+mTfDdK5+" +
        "NoV8b8e7/hiO+W+LGWDxrwMXQvFgIpfxLvhjMX7uJaFnUm+WAAAAVkGaVBuXwwQ2B3LFmWaqNy7FZREtYjpaZNT+GCmuWPqZ" +
        "kDDoAXEMT7hIcz+GI74V8sWAywZo+LLWLgNAw6xI6HSlMS6ffhiW5fe5WQPmA3TH87uE4rmWAAAAPEGaYNy+GCFtosxTlwjN" +
        "gCgfPTP8WxHfhjn6zRVvG1DP28vGdPhiO+dZYyx52VMIil/WKv4c83EtXJ0/LAAAAE9BmoDcvhggdyyXLHmWeaxWWyiJa/Jq" +
        "fwxefrHfKPPiMivG/nu5Lf4YomWUsixljdg14vLzCIpZ9Tz6ffhjxHukCR7DlpcS0Yc1Sbm4X6FgAAAAUkGaoEcvhgg17LMG" +
        "6jvYrKIlrTPumTfhgu2pbCH3NlgxEkUcPvO+EP/Cvvhit82ZYMoPQkx1qXl4DRFL8tYl34YtvG8O5ZywxLRhwU3D/4fjksAA" +
        "AABJQZrAVy+GIdyyPUzzLt1mst2URLWEHX0xHfhzLgmyWMRSKOKs+8b74YhplnmSx1tVXAilgu3mbv1v4Yy5fFWKYloWmTSb" +
        "wm3CwAAAAEBBmuBXL4YluWG7xWJfolr8FtQ4z8MaqpohpljnljEUgD59b/4YrfZYMeoNekvEeRiKX5+ffgkjsalyx/lmVYLA" +
        "AAAAMkGbAHcvhjq5r23Aq/TL/gkms1iHljAa/DFK66pi0Mvz638Md3Ng14/yzEtCniOp8RiWAAAANEGbICXL4b0iezIS1iGh" +
        "/k0Y/f2HOKMVmQreJdb8Vfw3z9YmWF5oZ9s3+HJbi6lRh0yb5YA="

    private const val TONE =
        "UklGRuYPAABXQVZFZm10IBAAAAABAAEAQB8AAEAfAAABAAgATElTVBoAAABJTkZPSVNGVA0AAABMYXZmNjMuMS4xMDIAAGRh" +
        "dGGgDwAAgIWKjY+PjoqFgHt2cnBwcXV5foSJjY+PjouGgXx3c3BwcXR4fYOIjI+PjoyHgn13c3BwcHN3fYKHi46Pj4yIg314" +
        "dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2e4CFio6Pj42KhYB6dXJwcHF1en+EiY2Pj46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8" +
        "d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBzd3yCh4uOj4+MiIN+eXRxcHBydnuBhoqOj4+NiYR/enVxcHBydXqAhYqNj4+OioWA" +
        "e3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBxdHh9g4iMj4+OjIeCfXdzcHBwc3d9goeLjo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmE" +
        "fnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBwcXV6f4SJjY+PjoqGgXt2cnBwcXR5foOIjI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yI" +
        "g314dHFwcHN3fIKHi46Pj4yIg355dHFwcHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCFio2Pj46KhYB7dnJwcHF1eX6EiY2Pj46L" +
        "hoF8d3NwcHF0eH2DiIyPj46Mh4J9d3NwcHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yBhouOj4+NiYR+eXVxcHBydnuAhYqOj4+N" +
        "ioWAenVycHBxdXp/hImNj4+OioaBe3ZycHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9goiMj4+PjIiDfXh0cXBwc3d8goeLjo+P" +
        "jIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5foSJjY+PjouGgXx3c3BwcXR4fYOIjI+P" +
        "joyHgn13c3BwcHN3fYKHi46Pj4yIg314dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2e4CFio6Pj42KhYB6dXJwcHF1en+EiY2P" +
        "j46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBzd3yCh4uOj4+MiIN+eXRxcHBydnuBhoqO" +
        "j4+NiYR/enVxcHBydXqAhYqNj4+OioWAe3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBxdHh9g4iMj4+OjIeCfXdzcHBwc3d9goeL" +
        "jo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmEfnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBwcXV6f4SJjY+PjoqGgXt2cnBwcXR5foOI" +
        "jI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yIg314dHFwcHN3fIKHi46Pj4yIg355dHFwcHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCF" +
        "io2Pj46KhYB7dnJwcHF1eX6EiY2Pj46LhoF8d3NwcHF0eH2DiIyPj46Mh4J9d3NwcHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yB" +
        "houOj4+NiYR+eXVxcHBydnuAhYqOj4+NioWAenVycHBxdXp/hImNj4+OioaBe3ZycHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9" +
        "goiMj4+PjIiDfXh0cXBwc3d8goeLjo+PjIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5" +
        "foSJjY+PjouGgXx3c3BwcXR4fYOIjI+PjoyHgn13c3BwcHN3fYKHi46Pj4yIg314dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2" +
        "e4CFio6Pj42KhYB6dXJwcHF1en+EiY2Pj46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBz" +
        "d3yCh4uOj4+MiIN+eXRxcHBydnuBhoqOj4+NiYR/enVxcHBydXqAhYqNj4+OioWAe3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBx" +
        "dHh9g4iMj4+OjIeCfXdzcHBwc3d9goeLjo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmEfnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBw" +
        "cXV6f4SJjY+PjoqGgXt2cnBwcXR5foOIjI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yIg314dHFwcHN3fIKHi46Pj4yIg355dHFw" +
        "cHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCFio2Pj46KhYB7dnJwcHF1eX6EiY2Pj46LhoF8d3NwcHF0eH2DiIyPj46Mh4J9d3Nw" +
        "cHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yBhouOj4+NiYR+eXVxcHBydnuAhYqOj4+NioWAenVycHBxdXp/hImNj4+OioaBe3Zy" +
        "cHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9goiMj4+PjIiDfXh0cXBwc3d8goeLjo+PjIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1" +
        "cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5foSJjY+PjouGgXx3c3BwcXR4fYOIjI+PjoyHgn13c3BwcHN3fYKHi46Pj4yIg314" +
        "dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2e4CFio6Pj42KhYB6dXJwcHF1en+EiY2Pj46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8" +
        "d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBzd3yCh4uOj4+MiIN+eXRxcHBydnuBhoqOj4+NiYR/enVxcHBydXqAhYqNj4+OioWA" +
        "e3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBxdHh9g4iMj4+OjIeCfXdzcHBwc3d9goeLjo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmE" +
        "fnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBwcXV6f4SJjY+PjoqGgXt2cnBwcXR5foOIjI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yI" +
        "g314dHFwcHN3fIKHi46Pj4yIg355dHFwcHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCFio2Pj46KhYB7dnJwcHF1eX6EiY2Pj46L" +
        "hoF8d3NwcHF0eH2DiIyPj46Mh4J9d3NwcHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yBhouOj4+NiYR+eXVxcHBydnuAhYqOj4+N" +
        "ioWAenVycHBxdXp/hImNj4+OioaBe3ZycHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9goiMj4+PjIiDfXh0cXBwc3d8goeLjo+P" +
        "jIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5foSJjY+PjouGgXx3c3BwcXR4fYOIjI+P" +
        "joyHgn13c3BwcHN3fYKHi46Pj4yIg314dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2e4CFio6Pj42KhYB6dXJwcHF1en+EiY2P" +
        "j46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBzd3yCh4uOj4+MiIN+eXRxcHBydnuBhoqO" +
        "j4+NiYR/enVxcHBydXqAhYqNj4+OioWAe3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBxdHh9g4iMj4+OjIeCfXdzcHBwc3d9goeL" +
        "jo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmEfnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBwcXV6f4SJjY+PjoqGgXt2cnBwcXR5foOI" +
        "jI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yIg314dHFwcHN3fIKHi46Pj4yIg355dHFwcHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCF" +
        "io2Pj46KhYB7dnJwcHF1eX6EiY2Pj46LhoF8d3NwcHF0eH2DiIyPj46Mh4J9d3NwcHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yB" +
        "houOj4+NiYR+eXVxcHBydnuAhYqOj4+NioWAenVycHBxdXp/hImNj4+OioaBe3ZycHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9" +
        "goiMj4+PjIiDfXh0cXBwc3d8goeLjo+PjIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5" +
        "foSJjY+PjouGgXx3c3BwcXR4fYOIjI+PjoyHgn13c3BwcHN3fYKHi46Pj4yIg314dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2" +
        "e4CFio6Pj42KhYB6dXJwcHF1en+EiY2Pj46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBz" +
        "d3yCh4uOj4+MiIN+eXRxcHBydnuBhoqOj4+NiYR/enVxcHBydXqAhYqNj4+OioWAe3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBx" +
        "dHh9g4iMj4+OjIeCfXdzcHBwc3d9goeLjo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmEfnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBw" +
        "cXV6f4SJjY+PjoqGgXt2cnBwcXR5foOIjI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yIg314dHFwcHN3fIKHi46Pj4yIg355dHFw" +
        "cHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCFio2Pj46KhYB7dnJwcHF1eX6EiY2Pj46LhoF8d3NwcHF0eH2DiIyPj46Mh4J9d3Nw" +
        "cHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yBhouOj4+NiYR+eXVxcHBydnuAhYqOj4+NioWAenVycHBxdXp/hImNj4+OioaBe3Zy" +
        "cHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9goiMj4+PjIiDfXh0cXBwc3d8goeLjo+PjIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1" +
        "cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5foSJjY+PjouGgXx3c3BwcXR4fYOIjI+PjoyHgn13c3BwcHN3fYKHi46Pj4yIg314" +
        "dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2e4CFio6Pj42KhYB6dXJwcHF1en+EiY2Pj46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8" +
        "d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBzd3yCh4uOj4+MiIN+eXRxcHBydnuBhoqOj4+NiYR/enVxcHBydXqAhYqNj4+OioWA" +
        "e3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBxdHh9g4iMj4+OjIeCfXdzcHBwc3d9goeLjo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmE" +
        "fnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBwcXV6f4SJjY+PjoqGgXt2cnBwcXR5foOIjI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yI" +
        "g314dHFwcHN3fIKHi46Pj4yIg355dHFwcHJ2e4GGio6Pj42JhH96dXFwcHJ1eg=="
}

/** What an engine said, in order. */
internal class RecordedEvents : MediaEngineEvents {
    val said = ArrayList<String>()
    var width = 0
    var height = 0
    var failure: MediaErrorCode? = null
    override fun ready() { said += "ready" }
    override fun playing() { said += "playing" }
    override fun paused() { said += "paused" }
    override fun ended() { said += "ended" }
    override fun buffering() { said += "buffering" }
    override fun failed(code: MediaErrorCode, message: String) { said += "failed"; failure = code }
    override fun videoSize(width: Int, height: Int) { this.width = width; this.height = height }
}
