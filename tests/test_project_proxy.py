"""Both public services restrict ingress to trusted proxy peers."""
import importlib.util
import ipaddress
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('project_proxy', Path(__file__).resolve().parents[1] / 'ops/configure-project-proxy.py')
proxy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(proxy)


class ProjectProxyTest(unittest.TestCase):
    def config(self):
        return {'HILL175_AUTH_MODE': 'development', 'HILL175_BEDROCK_ENABLED': 'true',
                'HILL175_CAMPUS_SITE_PUBLIC_URL': 'https://builds.example.org',
                'HILL175_BEDROCK_PUBLIC_URL': 'https://bedrock.example.org'}

    def test_services_restrict_proxy_peers_without_client_certificates(self):
        content = proxy.render(self.config(), [ipaddress.ip_network('173.245.48.0/20')])
        self.assertEqual(2, content.count('ssl_verify_client off;'))
        self.assertEqual(2, content.count('if ($hill175_project_cloudflare = 0)'))
        self.assertIn('geo $realip_remote_addr', content)
        self.assertIn('proxy_pass http://127.0.0.1:8788;', content)
        self.assertIn('proxy_pass http://127.0.0.1:19132;', content)
        self.assertIn('location /v1/join', content)
        self.assertIn('access_log off;', content)
        self.assertIn('proxy_cache off;', content)

    def test_campus_keeps_application_cache_policy(self):
        content = proxy.render(self.config(), [ipaddress.ip_network('173.245.48.0/20')])
        campus, bedrock = content.split('server_name bedrock.example.org;', 1)
        self.assertNotIn('add_header Cache-Control', campus)
        self.assertIn('add_header Cache-Control "no-store" always;', bedrock)

    def test_download_host_exposes_only_the_private_route_without_gallery(self):
        values = {'HILL175_AUTH_MODE': 'development',
                  'HILL175_STUDENT_DOWNLOAD_URL': 'https://downloads.example.org/student-map/'}
        content = proxy.render(values, [ipaddress.ip_network('173.245.48.0/20')])
        self.assertIn('server_name downloads.example.org;', content)
        self.assertIn('location ^~ /student-map/', content)
        self.assertIn('proxy_pass http://127.0.0.1:8791;', content)
        self.assertIn('location / { return 404; }', content)
        self.assertNotIn('127.0.0.1:8788', content)

    def test_disabling_last_site_withdraws_old_gallery_from_managed_config(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'projects.conf'
            target.write_text(proxy.MARKER + 'server { server_name builds.example.org; }\n')
            with patch.object(proxy, 'TARGET', target), patch.object(proxy, 'BACKUPS', Path(tmp)), patch.object(proxy.auth, 'run'):
                proxy.configure({'HILL175_AUTH_MODE': 'development'}, True)
            self.assertEqual(proxy.MARKER, target.read_text())

    def test_stream_backend_restricts_original_peer(self):
        content = proxy.render(self.config() | {'HILL175_NGINX_PROXY_PROTOCOL_PORT': '8444'},
                               [ipaddress.ip_network('173.245.48.0/20')])
        self.assertEqual(2, content.count('listen 127.0.0.1:8444 ssl proxy_protocol;'))
        self.assertIn('geo $proxy_protocol_addr $hill175_project_cloudflare', content)
        self.assertEqual(2, content.count('ssl_verify_client off;'))
        self.assertNotIn('listen 443 ssl;', content)

    def test_rejects_injection_and_ambiguous_hosts(self):
        for url in ('http://example.org', 'https://example.org/path', 'https://user@example.org',
                    'https://example.org:19132', 'https://bad;host.org'):
            with self.subTest(url=url), self.assertRaises(ValueError):
                proxy.sites(self.config() | {'HILL175_BEDROCK_PUBLIC_URL': url})
        with self.assertRaises(ValueError):
            proxy.sites(self.config() | {'HILL175_BEDROCK_PUBLIC_URL': 'https://builds.example.org'})


if __name__ == '__main__':
    unittest.main()
