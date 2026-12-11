"""Regression checks for the mixed FFM/ADM comparison runner."""
import unittest

from run_linux_multitype_compare import running_adm_processes, scrub


class MultitypeCompareTest(unittest.TestCase):
    def test_reads_supervisor_group_prefix_and_requires_running_state(self):
        output = """asn1codec:asn1codec_0            RUNNING   pid 19, uptime 0:01:07
asn1codec:asn1codec_1            RUNNING   pid 20, uptime 0:01:07
asn1codec:asn1codec_2            RUNNING   pid 21, uptime 0:01:07
asn1codec:asn1codec_3            RUNNING   pid 11, uptime 0:01:08
asn1codec:asn1codec_4            STOPPED   Not started
"""
        self.assertEqual(["0", "1", "2", "3"], running_adm_processes(output))

    def test_scrub_redacts_json_secrets_and_keys(self):
        sample = '{"ODE_RSU_PASSWORD": "secret-pass", "CONFLUENT_KEY": "key123", "token": "secret-tok"}'
        scrubbed = scrub(sample)
        self.assertNotIn("secret-pass", scrubbed)
        self.assertNotIn("key123", scrubbed)
        self.assertNotIn("secret-tok", scrubbed)


if __name__ == "__main__":
    unittest.main()
