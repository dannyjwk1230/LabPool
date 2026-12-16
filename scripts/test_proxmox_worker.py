import hashlib
import os
import tempfile
import unittest
from http.client import RemoteDisconnected
from pathlib import Path
from threading import Barrier, Lock
from unittest.mock import Mock, patch

from proxmox_worker import Api, OperationError, Proxmox, main, work_queue


SETTINGS = {
    "PVE_NODE": "node1", "PVE_TEMPLATE_VMID": "9000", "PVE_VMID_RANGE": "10000:10009",
    "PVE_VM_NAMESPACE": "labpool-test", "PVE_STORAGE": "local", "PVE_POOL": "labpool",
    "PVE_GUEST_NETWORK": "10.90.0.0/24", "PVE_FIRST_GUEST_IP": "10.90.0.10",
    "PVE_GUEST_GATEWAY": "10.90.0.1",
}
JOB = {"id": 1, "assignment": 1, "operation": "CREATE", "vcpus": 2, "memory": 2048,
       "disk": 20, "publicKey": "ssh-rsa Zml4dHVyZQ==", "vmId": 10000}
TEMPLATE = {"template": 1, "ide2": "local:vm-9000-cloudinit,media=cdrom", "scsi0": "local:base-9000-disk-0,size=10G"}
VM = {"name": "labpool-test-1", "description": "LabPool assignment 1 (labpool-test)",
      "cores": 2, "memory": 2048, "scsi0": "local:vm-10000-disk-0,size=20G"}


class FakeApi:
    def __init__(self, vm=VM, existing=False, volumes=()):
        self.vm = vm
        self.existing = existing
        self.volumes = volumes
        self.calls = []

    def call(self, method, path, *, form=None):
        self.calls.append((method, path, form))
        if method == "GET":
            if path == "/cluster/resources?type=vm":
                return {"data": [{"vmid": 10000}] if self.existing else []}
            if path == "/cluster/nextid?vmid=10000":
                return {"data": "10000"}
            if path == "/nodes/node1/storage/local/content?vmid=10000":
                return {"data": self.volumes}
            if path == "/nodes/node1/qemu/9000/config":
                return {"data": TEMPLATE}
            if path == "/nodes/node1/qemu/10000/config":
                return {"data": self.vm}
            if path.endswith("/status/current"):
                return {"data": {"status": "running"}}
            if "/tasks/" in path:
                return {"data": {"status": "stopped", "exitstatus": "OK"}}
        return {"data": "UPID:node1:fake"}


class ProxmoxWorkerTest(unittest.TestCase):
    @patch("proxmox_worker.process_job")
    def test_worker_starts_four_linked_jobs_before_claiming_a_fifth(self, process):
        proxmox = Mock(template=9000, linked_templates={9000})
        proxmox.available_vmids.return_value = list(range(10000, 10008))
        app = Mock()
        claims = iter({"id": number, "linkedCreate": True} for number in range(1, 6))
        first_batch = Barrier(4)
        lock = Lock()
        active = set()
        peak = 0

        def finish(_app, _proxmox, job):
            nonlocal peak
            with lock:
                active.add(job["id"])
                peak = max(peak, len(active))
            if job["id"] <= 4:
                first_batch.wait(timeout=5)
            with lock:
                active.remove(job["id"])
            return True

        def claim(*_args, **options):
            self.assertEqual(options["extra_headers"]["X-LabPool-Linked-Templates"], "9000")
            job = next(claims)
            if job["id"] == 5:
                self.assertEqual(peak, 4)
                self.assertLess(len(active), 4)
            return job

        process.side_effect = finish
        app.call.side_effect = claim
        with self.assertRaises(StopIteration):
            work_queue(app, proxmox, once=False)
        self.assertEqual(process.call_count, 5)
        self.assertFalse(active)

    def test_relay_closing_when_school_app_is_down_is_recoverable(self):
        api = Api("http://127.0.0.1:18081", "Bearer test", allow_local_http=True)
        with patch.object(api.opener, "open", side_effect=RemoteDisconnected()):
            with self.assertRaisesRegex(OperationError, "Could not obtain a response"):
                api.call("POST", "/worker/jobs/claim")

    @patch.dict(os.environ, {
        **SETTINGS,
        "PVE_URL": "https://pve.example.test:8006", "PVE_TOKEN_FILE": "pve-token",
        "LABPOOL_APP_URL": "http://127.0.0.1:18081", "LABPOOL_WORKER_TOKEN_FILE": "worker-token",
    }, clear=True)
    @patch("sys.argv", ["proxmox_worker.py", "--once"])
    @patch.object(Path, "read_text", return_value="fixture")
    @patch("proxmox_worker.Api")
    def test_claim_waits_until_the_proxmox_api_can_list_vmids(self, api_factory, _read_token):
        proxmox_api = Mock()
        proxmox_api.call.side_effect = OperationError("Proxmox unreachable")
        app_api = Mock()
        app_api.call.return_value = None
        api_factory.side_effect = [proxmox_api, app_api, proxmox_api, app_api]

        with patch("builtins.print"):
            self.assertEqual(main(), 1)
        proxmox_api.call.assert_called_once_with("GET", "/cluster/resources?type=vm")
        app_api.call.assert_not_called()

        proxmox_api.call.side_effect = None
        proxmox_api.call.return_value = {"data": []}
        self.assertEqual(main(), 0)
        app_api.call.assert_called_once_with("POST", "/worker/jobs/claim", payload=list(range(10000, 10010)))

    @patch.dict(os.environ, SETTINGS, clear=True)
    @patch("proxmox_worker.wait_for_ssh")
    def test_create_verifies_settings_before_starting(self, wait_for_ssh):
        api = FakeApi()
        result = Proxmox(api).execute(JOB)
        self.assertEqual(result, {"vmId": 10000, "templateVmid": 9000, "host": "10.90.0.10", "port": 22, "user": "student"})
        changes = [(method, path.split("/")[-1]) for method, path, form in api.calls if method != "GET"]
        self.assertEqual(changes, [("POST", "clone"), ("PUT", "config"), ("PUT", "resize"), ("POST", "start")])
        clone = next(form for _, path, form in api.calls if path.endswith("/clone"))
        self.assertEqual((clone["full"], clone["storage"]), (1, "local"))
        wait_for_ssh.assert_called_once_with("10.90.0.10")

    @patch.dict(os.environ, {**SETTINGS, "PVE_LINKED_TEMPLATE_VMIDS": "9000"}, clear=True)
    @patch("proxmox_worker.wait_for_ssh")
    def test_linked_template_uses_its_existing_storage_and_can_resize(self, wait_for_ssh):
        api = FakeApi()
        Proxmox(api).execute(JOB)
        clone = next(form for _, path, form in api.calls if path.endswith("/clone"))
        self.assertEqual(clone["full"], 0)
        self.assertNotIn("storage", clone)
        self.assertTrue(any(path.endswith("/resize") for _, path, _ in api.calls))
        wait_for_ssh.assert_called_once_with("10.90.0.10")

    @patch.dict(os.environ, {**SETTINGS, "PVE_LINKED_TEMPLATE_VMIDS": "9000", "PVE_STORAGE": "other"}, clear=True)
    def test_linked_template_on_another_storage_is_rejected_before_cloning(self):
        api = FakeApi()
        with self.assertRaisesRegex(OperationError, "must keep its disks on other"):
            Proxmox(api).execute(JOB)
        self.assertTrue(all(method == "GET" for method, _, _ in api.calls))

    @patch.dict(os.environ, SETTINGS, clear=True)
    def test_will_not_clone_over_an_existing_id(self):
        api = FakeApi(existing=True)
        self.assertEqual(Proxmox(api).available_vmids(), list(range(10001, 10010)))
        with self.assertRaisesRegex(OperationError, "already exists"):
            Proxmox(api).execute(JOB)
        self.assertTrue(all(method == "GET" for method, _, _ in api.calls))

    @patch.dict(os.environ, SETTINGS, clear=True)
    @patch("proxmox_worker.wait_for_ssh")
    def test_power_checks_ownership_and_does_not_repeat_an_uncertain_reboot(self, wait_for_ssh):
        reboot = {**JOB, "operation": "REBOOT"}
        api = FakeApi(existing=True)
        self.assertEqual(Proxmox(api).execute(reboot), {"vmId": 10000})
        self.assertEqual([path for method, path, _ in api.calls if method == "POST"],
                         ["/nodes/node1/qemu/10000/status/reboot"])
        resumed = FakeApi(existing=True)
        Proxmox(resumed).execute({**reboot, "recovering": True})
        self.assertTrue(all(method == "GET" for method, _, _ in resumed.calls))
        self.assertEqual(wait_for_ssh.call_count, 2)
        other = FakeApi(vm={**VM, "name": "foreign-vm"})
        with self.assertRaisesRegex(OperationError, "ownership"):
            Proxmox(other).execute({**JOB, "operation": "START"})
        self.assertTrue(all(method == "GET" for method, _, _ in other.calls))

    @patch.dict(os.environ, SETTINGS, clear=True)
    @patch("proxmox_worker.wait_for_ssh")
    def test_reset_replaces_only_owned_vm_and_never_deletes_its_retry_replacement(self, wait_for_ssh):
        reset = {**JOB, "operation": "RESET", "id": 50}
        replacement = {**VM, "description": VM["description"] + " reset 50", "ciuser": "student",
                       "sshkeys": "ssh-rsa%20Zml4dHVyZQ%3D%3D", "ipconfig0": "ip=10.90.0.10/24,gw=10.90.0.1"}

        class ResetApi(FakeApi):
            def call(self, method, path, *, form=None):
                result = super().call(method, path, form=form)
                if method == "DELETE":
                    self.existing = False
                elif method == "POST" and path.endswith("/clone"):
                    self.existing = True
                    self.vm = replacement
                return result

        api = ResetApi(existing=True)
        self.assertEqual(Proxmox(api).execute(reset)["host"], "10.90.0.10")
        self.assertEqual([path.rsplit("/", 1)[-1] for method, path, _ in api.calls if method != "GET"],
                         ["shutdown", "10000", "clone", "config", "resize", "start"])
        api.calls.clear()
        self.assertEqual(Proxmox(api).execute({**reset, "recovering": True})["vmId"], 10000)
        self.assertTrue(all(method == "GET" for method, _, _ in api.calls))
        too_small = FakeApi(existing=True)
        with self.assertRaisesRegex(OperationError, "smaller"):
            Proxmox(too_small).execute({**reset, "disk": 5})
        self.assertTrue(all(method == "GET" for method, _, _ in too_small.calls))
        self.assertEqual(wait_for_ssh.call_count, 2)

    @patch.dict(os.environ, SETTINGS, clear=True)
    @patch("proxmox_worker.wait_for_ssh")
    def test_reuses_reserved_id_for_assignment_beyond_range_size(self, wait_for_ssh):
        api = FakeApi(vm={**VM, "name": "labpool-test-301", "description": "LabPool assignment 301 (labpool-test)"})
        provisioned = Proxmox(api).execute({**JOB, "assignment": 301})
        self.assertEqual(provisioned["vmId"], 10000)
        self.assertEqual(provisioned["host"], "10.90.0.10")

    @patch.dict(os.environ, SETTINGS, clear=True)
    def test_release_cannot_delete_a_new_assignment_reusing_the_id(self):
        api = FakeApi()
        with self.assertRaisesRegex(OperationError, "ownership"):
            Proxmox(api).execute({**JOB, "assignment": 301, "operation": "RELEASE"})
        self.assertTrue(all(method == "GET" for method, _, _ in api.calls))

    @patch.dict(os.environ, SETTINGS, clear=True)
    @patch("proxmox_worker.wait_for_ssh")
    def test_recovers_existing_running_vm_without_cloning_or_restarting(self, wait_for_ssh):
        vm = {**VM, "ciuser": "student", "sshkeys": "ssh-rsa%20Zml4dHVyZQ%3D%3D",
              "ipconfig0": "gw=10.90.0.1,ip=10.90.0.10/24"}
        api = FakeApi(vm=vm, existing=True)
        self.assertEqual(Proxmox(api).execute({**JOB, "recovering": True})["vmId"], 10000)
        self.assertTrue(all(method == "GET" for method, _, _ in api.calls))
        wait_for_ssh.assert_called_once_with("10.90.0.10")

        api = FakeApi(vm={**vm, "lock": "clone"}, existing=True)
        with self.assertRaisesRegex(OperationError, "locked"):
            Proxmox(api).execute({**JOB, "recovering": True})
        self.assertTrue(all(method == "GET" for method, _, _ in api.calls))

    @patch.dict(os.environ, SETTINGS, clear=True)
    def test_recovers_missing_vm_release_only_if_no_disks_remain(self):
        job = {**JOB, "operation": "RELEASE", "recovering": True}
        api = FakeApi(volumes=[{"volid": "local:vm-10000-disk-0"}])
        with self.assertRaisesRegex(OperationError, "still contains disks"):
            Proxmox(api).execute(job)
        self.assertTrue(all(method == "GET" for method, _, _ in api.calls))
        api = FakeApi()
        self.assertEqual(Proxmox(api).execute(job), {"vmId": 10000})
        self.assertTrue(all(method == "GET" for method, _, _ in api.calls))

    @patch.dict(os.environ, SETTINGS, clear=True)
    @patch("proxmox_worker.wait_for_ssh")
    def test_recovery_creates_only_after_checking_reserved_id_and_disks(self, wait_for_ssh):
        job = {**JOB, "recovering": True}
        api = FakeApi(volumes=[{"volid": "local:vm-10000-disk-0"}])
        with self.assertRaisesRegex(OperationError, "still contains disks"):
            Proxmox(api).execute(job)
        self.assertTrue(all(method == "GET" for method, _, _ in api.calls))
        api = FakeApi()
        self.assertEqual(Proxmox(api).execute(job)["vmId"], 10000)
        self.assertEqual(api.calls[1][:2], ("GET", "/cluster/nextid?vmid=10000"))

    @patch.dict(os.environ, {**SETTINGS, "PVE_GUEST_BRIDGE": "vmbr0"}, clear=True)
    @patch("proxmox_worker.wait_for_ssh")
    def test_bridge_uses_a_mac_bound_to_the_vmid(self, wait_for_ssh):
        api = FakeApi(vm={**VM, "net0": "virtio=02:4C:00:00:27:10,bridge=vmbr0"})
        Proxmox(api).execute(JOB)
        config = next(form for method, path, form in api.calls if method == "PUT" and path.endswith("/config"))
        self.assertEqual(config["net0"], "virtio=02:4c:00:00:27:10,bridge=vmbr0")

        api = FakeApi()
        with self.assertRaisesRegex(OperationError, "network identity"):
            Proxmox(api).execute(JOB)
        self.assertFalse(any(path.endswith("/status/start") for _, path, _ in api.calls))

    @patch.dict(os.environ, SETTINGS, clear=True)
    def test_release_requires_the_ownership_marker(self):
        api = FakeApi(vm={**VM, "description": "unrelated machine"})
        with self.assertRaisesRegex(OperationError, "ownership"):
            Proxmox(api).execute({**JOB, "operation": "RELEASE", "vmId": 10000})
        self.assertTrue(all(method == "GET" for method, _, _ in api.calls))

    @patch.dict(os.environ, SETTINGS, clear=True)
    def test_release_waits_for_shutdown_and_deletion(self):
        api = FakeApi()
        result = Proxmox(api).execute({**JOB, "operation": "RELEASE", "vmId": 10000})
        self.assertEqual(result, {"vmId": 10000})
        methods = [method for method, path, form in api.calls if method != "GET"]
        self.assertEqual(methods, ["POST", "DELETE"])
        self.assertEqual(api.calls[-1][:2], ("GET", "/nodes/node1/storage/local/content?vmid=10000"))

    @patch.dict(os.environ, SETTINGS, clear=True)
    @patch("proxmox_worker.wait_for_ssh")
    def test_jump_key_is_limited_and_revoked_on_release(self, wait_for_ssh):
        with tempfile.TemporaryDirectory() as directory:
            os.environ.update(PVE_STUDENT_JUMP_HOST="jump.labpool.test", PVE_STUDENT_JUMP_KEYS=directory)
            pve = Proxmox(FakeApi())
            address = pve.execute(JOB)
            entry = Path(directory) / "10000.pub"
            self.assertEqual(address["jumpHost"], "jump.labpool.test")
            self.assertEqual(address["jumpUser"], "labpool-jump")
            self.assertTrue(address["jumpExec"])
            digest = hashlib.sha256(JOB["publicKey"].encode("ascii")).hexdigest()
            self.assertEqual(entry.read_text().strip(),
                             f'restrict,command="/usr/local/libexec/labpool-student-ssh 10000 10.90.0.10 {digest}" {JOB["publicKey"]}')
            pve.execute({**JOB, "operation": "RELEASE", "vmId": 10000})
            self.assertFalse(entry.exists())


if __name__ == "__main__":
    unittest.main()
