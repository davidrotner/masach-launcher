package io.github.davidrotner.masach.remote.links

/** Verbatim link policy fixtures from contracts/v1/fixtures/policy-cases.json. */
object ContractLinkFixtures {
    val valid: List<String> = listOf(
        "https://media.example.com/videos/synthetic.mp4",
        "https://www.example.org/watch?v=synthetic123",
        "https://example.com/stream.m3u8",
        "https://example.com:443/path/to/video.mp4",
        "https://example.com/path%20with%20space",
        "https://sub.example.com/a/b/c?x=1&y=2#frag"
    )

    val invalid: List<String> = listOf(
        "http://example.com/",
        "HTTPS://example.com/",
        "https://example.com:8443/",
        "https://example.com:0443/",
        "https://user@example.com/",
        "https://user:pass@example.com/",
        "https://example.com:443@127.0.0.1/",
        "https://localhost/",
        "https://app.localhost/",
        "https://printer.local/",
        "https://metadata.google.internal/",
        "https://machine.localdomain/",
        "https://router.lan/",
        "https://127.0.0.1/",
        "https://127.1.2.3/",
        "https://0.0.0.0/",
        "https://10.0.0.1/",
        "https://172.16.0.1/",
        "https://192.168.1.10/",
        "https://169.254.169.254/latest/meta-data/",
        "https://100.64.0.1/",
        "https://224.0.0.1/",
        "https://255.255.255.255/",
        "https://[::1]/",
        "https://[::]/",
        "https://[fe80::1]/",
        "https://[fc00::1]/",
        "https://[ff02::1]/",
        "https://[::ffff:127.0.0.1]/",
        "https://2130706433/",
        "https://0x7f000001/",
        "https://example.com\\@127.0.0.1/",
        "https://example.com/\nnext",
        "https://example.com/\u0000",
        "https://example.com/%0d%0aSet-Cookie:x",
        "https://example.com/space here",
        "https://example..com/",
        "https://example.com./",
        "https://-bad.example.com/",
        "https://example.com:443:443/",
        "https:///no-host",
        "javascript:alert(1)",
        "file:///etc/passwd",
        "data:text/html,hello",
        "intent://scan/#Intent;scheme=zxing;end",
        "https://example.com/" + "a".repeat(4080)
    )
}
