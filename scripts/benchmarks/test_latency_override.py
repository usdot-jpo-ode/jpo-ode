"""The measured ODE override must follow the current Compose settings."""
import json
import unittest

from run_linux_ffmlib_latency import (
    mismatched_settings, uncapped_override_text, with_codec_mode, workload_settings)


class LatencyOverrideTest(unittest.TestCase):
    def test_workload_uses_shared_producer_settings_and_one_listener(self):
        settings = workload_settings()
        text = uncapped_override_text()
        self.assertEqual("1", settings["ODE_FFM_LISTENER_CONCURRENCY"])
        self.assertEqual("0", settings["KAFKA_LINGER_MS"])
        self.assertEqual("none", settings["KAFKA_COMPRESSION_TYPE"])
        self.assertNotIn("ODE_FFM_PRODUCER_LINGER_MS", settings)
        self.assertNotIn("ODE_FFM_PRODUCER_COMPRESSION_TYPE", settings)
        self.assertNotIn("ODE_FFM_PRODUCER_", text)
        for key, value in settings.items():
            self.assertIn(f"{key}: {json.dumps(value)}", text)

    def test_external_mode_keeps_producer_settings_and_rejects_stale_values(self):
        external = with_codec_mode(uncapped_override_text(), "external")
        self.assertIn('ODE_ASN1_CODEC_MODE: "external"', external)
        self.assertNotIn('ODE_ASN1_CODEC_MODE: "ffm"', external)
        self.assertIn('KAFKA_LINGER_MS: "0"', external)
        rendered = [f"{key}={value}" for key, value in workload_settings("external").items()]
        self.assertEqual([], mismatched_settings(rendered, workload_settings("external")))
        stale = dict(workload_settings())
        stale["ODE_FFM_LISTENER_CONCURRENCY"] = "4"
        stale["KAFKA_LINGER_MS"] = "1"
        del stale["KAFKA_COMPRESSION_TYPE"]
        self.assertEqual(
            ["ODE_FFM_LISTENER_CONCURRENCY", "KAFKA_LINGER_MS", "KAFKA_COMPRESSION_TYPE"],
            mismatched_settings(stale, workload_settings()))


if __name__ == "__main__":
    unittest.main()
