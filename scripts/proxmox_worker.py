#!/usr/bin/env python3
"""Run the LabPool VM job worker on the Proxmox EC2 host."""

import argparse
import hashlib
import ipaddress
import json
import os
import re
import socket
import ssl
import tempfile
import time
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
from datetime import datetime, timezone
from http.client import HTTPException
from pathlib import Path
from threading import Event, Thread
from urllib.error import HTTPError
from urllib.parse import quote, unquote, urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, HTTPSHandler, Request, build_opener


class OperationError(RuntimeError):
    pass


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Api:
    def __init__(self, base, authorization, ca_file=None, *, allow_local_http=False, server_code=None):
        url = urlsplit(base)
        if not url.hostname or url.username or url.password or url.query or url.fragment:
            raise ValueError("Use an API base URL with a hostname and no credentials")
        local_http = allow_local_http and url.scheme == "http" and url.hostname in {"localhost", "127.0.0.1", "::1"}
        if url.scheme != "https" and not local_http:
            raise ValueError("An HTTPS API URL is required outside a local SSH tunnel")
        self.base = base.rstrip("/")
        self.authorization = authorization
        self.server_code = server_code
        self.opener = build_opener(NoRedirect(), HTTPSHandler(context=ssl.create_default_context(cafile=ca_file)))

    def call(self, method, path, *, form=None, payload=None, attempt=None, extra_headers=None):
        headers = {"Authorization": self.authorization, "Accept": "application/json"}
        if self.server_code is not None:
            headers["X-LabPool-Server"] = self.server_code
            headers["X-LabPool-Power"] = "1"
        if attempt is not None:
            headers["X-LabPool-Attempt"] = str(attempt)
        if extra_headers:
            headers.update(extra_headers)
        data = None
        if form is not None:
            data = urlencode(form).encode()
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        elif payload is not None:
            data = json.dumps(payload).encode()
            headers["Content-Type"] = "application/json"
        request = Request(self.base + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(request, timeout=15) as response:
                contents = response.read()
                return json.loads(contents) if contents else None
        except HTTPError as failure:
            raise OperationError(f"{method} {path} returned HTTP {failure.code}") from failure
        except (OSError, HTTPException, json.JSONDecodeError) as failure:
            raise OperationError(f"Could not obtain a response for {method} {path}") from failure


class Proxmox:
    def __init__(self, api):
        self.api = api
        self.node = quote(os.environ["PVE_NODE"], safe="")
        self.template = int(os.environ["PVE_TEMPLATE_VMID"])
        self.templates = {self.template}
        self.templates.update(int(value) for value in os.environ.get("PVE_TEMPLATE_VMIDS", "").split(",") if value.strip())
        self.linked_templates = {
            int(value) for value in os.environ.get("PVE_LINKED_TEMPLATE_VMIDS", "").split(",") if value.strip()
        }
        if not self.linked_templates.issubset(self.templates):
            raise ValueError("PVE_LINKED_TEMPLATE_VMIDS must refer to configured templates")
        self.first_id, self.last_id = map(int, os.environ["PVE_VMID_RANGE"].split(":", 1))
        if (not 100 <= self.first_id <= self.last_id <= 999_999_999
                or self.last_id - self.first_id >= 1024
                or any(not 100 <= vmid <= 999_999_999 or self.first_id <= vmid <= self.last_id for vmid in self.templates)):
            raise ValueError("PVE_VMID_RANGE must be a dedicated range outside the source template ID")
        self.namespace = os.environ["PVE_VM_NAMESPACE"]
        self.user = os.environ.get("PVE_STUDENT_USER", "student")
        self.disk = os.environ.get("PVE_TEMPLATE_DISK", "scsi0")
        if not re.fullmatch(r"[a-z][a-z0-9-]{0,24}", self.namespace) or not re.fullmatch(r"[a-z_][a-z0-9_-]{0,31}", self.user):
            raise ValueError("Invalid VM namespace or guest username")
        self.storage = os.environ["PVE_STORAGE"]
        self.pool = os.environ["PVE_POOL"]
        self.network = ipaddress.IPv4Network(os.environ["PVE_GUEST_NETWORK"])
        self.first_ip = ipaddress.IPv4Address(os.environ["PVE_FIRST_GUEST_IP"])
        self.gateway = ipaddress.IPv4Address(os.environ["PVE_GUEST_GATEWAY"])
        last_ip = self.first_ip + (self.last_id - self.first_id)
        if not (self.network.network_address < self.first_ip <= last_ip < self.network.broadcast_address
                and self.network.network_address < self.gateway < self.network.broadcast_address
                and not self.first_ip <= self.gateway <= last_ip):
            raise ValueError("Configure a usable guest address for every VMID and a gateway outside that range")
        self.bridge = os.environ.get("PVE_GUEST_BRIDGE")
        if self.bridge and not re.fullmatch(r"[a-zA-Z0-9_-]{1,15}", self.bridge):
            raise ValueError("Invalid PVE_GUEST_BRIDGE")
        self.ssh_alias = os.environ.get("PVE_STUDENT_SSH_HOST")
        self.ssh_port_base = int(os.environ.get("PVE_STUDENT_SSH_PORT_BASE", "0"))
        self.jump_host = os.environ.get("PVE_STUDENT_JUMP_HOST")
        self.jump_port = int(os.environ.get("PVE_STUDENT_JUMP_PORT", "22"))
        self.jump_user = os.environ.get("PVE_STUDENT_JUMP_USER", "labpool-jump")
        jump_keys = os.environ.get("PVE_STUDENT_JUMP_KEYS")
        self.jump_keys = Path(jump_keys) if jump_keys else None
        self.guest_dns = os.environ.get("PVE_GUEST_DNS")
        if bool(self.ssh_alias) != bool(self.ssh_port_base):
            raise ValueError("Set both the student SSH forwarding host and port base, or neither")
        if self.ssh_alias and not 1 <= self.ssh_port_base <= self.ssh_port_base + self.last_id - self.first_id <= 65535:
            raise ValueError("Student SSH forwarding port range is invalid")
        if bool(self.jump_host) != bool(self.jump_keys) or (self.jump_host and self.ssh_alias):
            raise ValueError("Use either student port forwarding or a dedicated SSH jump host")
        if self.jump_keys and not self.jump_keys.is_dir():
            raise ValueError("The jump host key directory must exist")

    def resource(self, vmid):
        return f"/nodes/{self.node}/qemu/{vmid}"

    def get(self, path):
        return self.api.call("GET", path)["data"]

    def occupied_vmids(self):
        return {int(resource["vmid"]) for resource in self.get("/cluster/resources?type=vm")}

    def available_vmids(self):
        occupied = self.occupied_vmids()
        return [vmid for vmid in range(self.first_id, self.last_id + 1) if vmid not in occupied]

    def template_config(self, vmid):
        config = self.get(self.resource(vmid) + "/config")
        if not config.get("template") or "cloudinit" not in " ".join(str(value) for value in config.values()):
            raise OperationError(f"VMID {vmid} is not a Cloud-Init template")
        if vmid in self.linked_templates:
            drives = [value for key, value in config.items()
                      if re.fullmatch(r"(?:scsi|virtio|sata|ide|efidisk|tpmstate)\d+", key) and ":" in str(value)]
            if (not str(config.get(self.disk, "")).startswith(self.storage + ":")
                    or any(not value.startswith(self.storage + ":") for value in drives)):
                raise OperationError(f"Linked template {vmid} must keep its disks on {self.storage}")
        return config

    def preflight(self):
        storage = self.get(f"/nodes/{self.node}/storage/{quote(self.storage, safe='')}/status")
        if not storage.get("active") or not storage.get("enabled"):
            raise OperationError("Configured VM storage is inactive")
        free = int(storage["avail"]) // (1024 ** 3)
        templates = []
        failures = []
        for vmid in sorted(self.templates):
            try:
                config = self.template_config(vmid)
                templates.append({"vmid": vmid, "name": config.get("name") or f"Template {vmid}"})
            except OperationError as failure:
                failures.append(str(failure))
        detail = "; ".join(failures) or f"{self.storage}, bridge {self.bridge or 'from template'}, network {self.network}"
        observed_at = datetime.now(timezone.utc).isoformat()
        resources = self.get("/cluster/resources?type=vm")
        occupied = {int(resource["vmid"]) for resource in resources}
        vm_states = []
        for resource in resources:
            vmid = int(resource["vmid"])
            match = re.fullmatch(rf"{re.escape(self.namespace)}-([1-9][0-9]{{0,18}})", resource.get("name", ""))
            status = resource.get("status")
            if (match and resource.get("type") == "qemu" and resource.get("node") == unquote(self.node)
                    and self.first_id <= vmid <= self.last_id and status in {"running", "stopped"}):
                assignment = int(match[1])
                if assignment <= 2**63 - 1:
                    vm_states.append({"assignment": assignment, "vmId": vmid, "state": status.upper()})
        return {"node": unquote(self.node), "healthy": not failures, "detail": detail,
                "storageFreeGib": free, "freeVmids": sum(vmid not in occupied for vmid in range(self.first_id, self.last_id + 1)),
                "templates": templates, "observedAt": observed_at, "vmStates": vm_states}

    def confirm_deleted(self, vmid):
        if str(self.get(f"/cluster/nextid?vmid={vmid}")) != str(vmid):
            raise OperationError(f"Proxmox did not confirm that VMID {vmid} is free")
        volumes = self.get(f"/nodes/{self.node}/storage/{quote(self.storage, safe='')}/content?vmid={vmid}")
        if volumes:
            raise OperationError(f"Storage still contains disks for VMID {vmid}")

    def wait(self, upid):
        if not isinstance(upid, str) or not upid.startswith("UPID:"):
            raise OperationError("Proxmox did not return a task ID")
        deadline = time.monotonic() + 420
        path = f"/nodes/{self.node}/tasks/{quote(upid, safe='')}/status"
        while time.monotonic() < deadline:
            result = self.get(path)
            if result["status"] == "stopped":
                if result.get("exitstatus") != "OK":
                    raise OperationError(f"Proxmox task failed: {result.get('exitstatus') or 'unknown result'} ({upid})")
                return
            time.sleep(2)
        raise OperationError(f"Timed out waiting for a Proxmox task ({upid})")

    def execute(self, job):
        vmid = job["vmId"]
        if not isinstance(vmid, int) or not self.first_id <= vmid <= self.last_id:
            raise OperationError("The reserved VMID is outside the configured range")
        slot = vmid - self.first_id
        name = f"{self.namespace}-{job['assignment']}"
        marker = self.marker(job, job.get("resetRevision", 0))
        if job["operation"] == "CREATE":
            return self.create(job, slot, vmid, name, marker)
        if job["operation"] == "RELEASE":
            return self.release(vmid, name, marker, job.get("recovering", False))
        if job["operation"] in {"START", "REBOOT"}:
            return self.power(job, slot, vmid, name, marker)
        if job["operation"] == "RESET":
            return self.reset(job, slot, vmid, name, marker)
        raise OperationError("Unexpected VM operation")

    def marker(self, job, revision):
        base = f"LabPool assignment {job['assignment']} ({self.namespace})"
        return f"{base} reset {revision}" if revision else base

    def power(self, job, slot, vmid, name, marker):
        resource = self.resource(vmid)
        self.check_ownership(self.get(resource + "/config"), name, marker)
        status = self.get(resource + "/status/current")["status"]
        if status not in {"running", "stopped"}:
            raise OperationError("VM power state could not be verified")
        if job["operation"] == "REBOOT" and not job.get("recovering", False):
            if status != "running":
                raise OperationError("Only a running VM can be rebooted")
            self.wait(self.api.call("POST", resource + "/status/reboot")["data"])
        elif status == "stopped":
            self.wait(self.api.call("POST", resource + "/status/start")["data"])
        wait_for_ssh(str(self.first_ip + slot))
        if self.get(resource + "/status/current")["status"] != "running":
            raise OperationError("The VM did not reach the running state")
        return {"vmId": vmid}

    def reset(self, job, slot, vmid, name, marker):
        self.validate_public_key(job)
        next_marker = self.marker(job, job["id"])
        recovering = job.get("recovering", False)
        if vmid in self.occupied_vmids():
            config = self.get(self.resource(vmid) + "/config")
            if recovering and config.get("description") == next_marker:
                # The replacement may already be in use. Never delete it for this job again.
                return self.create(job, slot, vmid, name, next_marker, resume_reset=True)
        self.clone_source(job)
        self.release(vmid, name, marker, recovering)
        return self.create(job, slot, vmid, name, next_marker)

    @staticmethod
    def validate_public_key(job):
        if not job["publicKey"] or not re.fullmatch(r"ssh-rsa [A-Za-z0-9+/=]+", job["publicKey"]):
            raise OperationError("The job lacks a usable student public key")

    def create(self, job, slot, vmid, name, marker, *, resume_reset=False):
        self.validate_public_key(job)
        guest = self.first_ip + slot
        if guest not in self.network or self.gateway not in self.network or guest in (
            self.gateway, self.network.network_address, self.network.broadcast_address
        ):
            raise OperationError("The requested VM has no usable guest IP")
        resource = self.resource(vmid)
        settings = {
            "description": marker, "sockets": 1, "cores": job["vcpus"], "memory": job["memory"], "balloon": 0,
            "ciuser": self.user, "sshkeys": quote(job["publicKey"], safe=""),
            "ipconfig0": f"ip={guest}/{self.network.prefixlen},gw={self.gateway}",
        }
        if self.guest_dns:
            settings["nameserver"] = self.guest_dns
        if self.bridge:
            mac = (b"\x02\x4c" + vmid.to_bytes(4, "big")).hex(":")
            settings["net0"] = f"virtio={mac},bridge={self.bridge}"
        existing = vmid in self.occupied_vmids()
        if existing and not job.get("recovering", False):
            raise OperationError(f"Target VMID {vmid} already exists; inspect it before any retry")
        if not existing:
            if job.get("recovering", False):
                self.confirm_deleted(vmid)
            self.clone(job, vmid, name, settings)
        configured = self.get(resource + "/config")
        self.check_ownership(configured, name, marker)
        if resume_reset and not self.matches_settings(configured, settings, job):
            if self.get(resource + "/status/current")["status"] != "stopped":
                raise OperationError("The replacement VM is running with incomplete settings")
            self.configure(job, vmid, settings, disk_size(configured.get(self.disk, "")))
            configured = self.get(resource + "/config")
            self.check_ownership(configured, name, marker)
        if (int(configured.get("cores", 0)) != job["vcpus"] or int(configured.get("memory", 0)) != job["memory"]
                or disk_size(configured.get(self.disk, "")) != job["disk"]):
            raise OperationError("The saved VM configuration does not match the assignment")
        if self.bridge and not set(settings["net0"].lower().split(",")).issubset(
            configured.get("net0", "").lower().split(",")
        ):
            raise OperationError("The saved VM network identity does not match the assignment")
        if existing and (configured.get("ciuser") != self.user
                         or unquote(configured.get("sshkeys", "")).strip() != job["publicKey"]
                         or set(configured.get("ipconfig0", "").split(",")) != set(settings["ipconfig0"].split(","))):
            raise OperationError("The existing VM's Cloud-Init user, student key or IP differs from the assignment")
        if not existing or self.get(resource + "/status/current")["status"] != "running":
            self.wait(self.api.call("POST", resource + "/status/start")["data"])
        wait_for_ssh(str(guest))
        result = {"vmId": vmid, "templateVmid": job.get("templateVmid") or self.template, "host": self.ssh_alias or str(guest),
                  "port": self.ssh_port_base + slot if self.ssh_alias else 22, "user": self.user}
        if self.jump_keys:
            self.allow_jump(vmid, guest, job["publicKey"])
            result.update(jumpHost=self.jump_host, jumpPort=self.jump_port, jumpUser=self.jump_user, jumpExec=True)
        return result

    def matches_settings(self, config, settings, job):
        return (int(config.get("cores", 0)) == job["vcpus"] and int(config.get("memory", 0)) == job["memory"]
                and disk_size(config.get(self.disk, "")) == job["disk"] and config.get("ciuser") == self.user
                and unquote(config.get("sshkeys", "")).strip() == job["publicKey"]
                and set(config.get("ipconfig0", "").split(",")) == set(settings["ipconfig0"].split(","))
                and (not self.bridge or set(settings["net0"].lower().split(",")).issubset(
                    config.get("net0", "").lower().split(","))))

    def clone_source(self, job):
        template_vmid = job.get("templateVmid") or self.template
        if template_vmid not in self.templates:
            raise OperationError("The assigned template is not enabled on this worker")
        template = self.template_config(template_vmid)
        original_size = disk_size(template.get(self.disk, ""))
        if job["disk"] < original_size:
            raise OperationError("The requested disk is smaller than the template disk")
        return template_vmid, original_size

    def clone(self, job, vmid, name, settings):
        template_vmid, original_size = self.clone_source(job)
        linked = template_vmid in self.linked_templates
        options = {
            "newid": vmid, "name": name, "description": settings["description"],
            "full": 0 if linked else 1, "pool": self.pool,
        }
        if not linked:
            options["storage"] = self.storage
        self.wait(self.api.call("POST", self.resource(template_vmid) + "/clone", form=options)["data"])
        self.configure(job, vmid, settings, original_size)

    def configure(self, job, vmid, settings, disk_before):
        if disk_before > job["disk"]:
            raise OperationError("The target VM disk is larger than the assignment")
        resource = self.resource(vmid)
        self.api.call("PUT", resource + "/config", form=settings)
        if job["disk"] > disk_before:
            task = self.api.call("PUT", resource + "/resize", form={"disk": self.disk, "size": f"{job['disk']}G"})["data"]
            if task is not None:
                self.wait(task)

    @staticmethod
    def check_ownership(config, name, marker):
        if config.get("name") != name or config.get("description") != marker:
            raise OperationError("VM ownership could not be confirmed")
        if config.get("lock"):
            raise OperationError("Proxmox has locked this VM for another operation")

    def allow_jump(self, vmid, guest, public_key):
        digest = hashlib.sha256(public_key.encode("ascii")).hexdigest()
        command = f"/usr/local/libexec/labpool-student-ssh {vmid} {guest} {digest}"
        staging = tempfile.NamedTemporaryFile(mode="w", encoding="ascii", dir=self.jump_keys, delete=False)
        path = Path(staging.name)
        try:
            with staging:
                if hasattr(os, "fchmod"):
                    os.fchmod(staging.fileno(), 0o640)
                staging.write(f'restrict,command="{command}" {public_key}\n')
            path.replace(self.jump_keys / f"{vmid}.pub")
        finally:
            path.unlink(missing_ok=True)

    def release(self, vmid, name, marker, recovering):
        resource = self.resource(vmid)
        if recovering and vmid not in self.occupied_vmids():
            self.confirm_deleted(vmid)
            if self.jump_keys:
                (self.jump_keys / f"{vmid}.pub").unlink(missing_ok=True)
            return {"vmId": vmid}
        self.check_ownership(self.get(resource + "/config"), name, marker)
        if self.jump_keys:
            (self.jump_keys / f"{vmid}.pub").unlink(missing_ok=True)
        if self.get(resource + "/status/current")["status"] != "stopped":
            self.wait(self.api.call("POST", resource + "/status/shutdown", form={"timeout": 60})["data"])
        self.wait(self.api.call("DELETE", resource)["data"])
        self.confirm_deleted(vmid)
        return {"vmId": vmid}


def disk_size(configuration):
    match = re.search(r"(?:^|,)size=(\d+)([KMGT])(?:,|$)", configuration)
    if match is None:
        raise OperationError("The template disk capacity could not be read")
    amount, unit = match.groups()
    return int(amount) * {"K": 1 / 1048576, "M": 1 / 1024, "G": 1, "T": 1024}[unit]


def wait_for_ssh(guest):
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        try:
            with socket.create_connection((guest, 22), timeout=3) as connection:
                if connection.makefile("rb").readline(1024).startswith(b"SSH-"):
                    return
        except OSError:
            pass
        time.sleep(3)
    raise OperationError("The VM started but did not respond on its guest SSH port")


def report_heartbeat(app, proxmox, shutdown):
    while not shutdown.is_set():
        try:
            data = proxmox.preflight()
        except (OperationError, KeyError, TypeError, ValueError, OSError) as failure:
            data = {"node": unquote(proxmox.node), "healthy": False, "detail": str(failure)}
        try:
            app.call("POST", "/worker/heartbeat", payload=data)
        except OperationError:
            # Claims report application connectivity. Heartbeats must not interrupt running jobs.
            pass
        shutdown.wait(30)


def process_job(app, proxmox, job):
    path = f"/worker/jobs/{job['id']}"
    try:
        result = proxmox.execute(job)
        app.call("POST", path + "/complete", payload=result, attempt=job["attempt"])
        print(f"Completed job {job['id']} for VM {result['vmId']}", flush=True)
        return True
    except (OperationError, ValueError, KeyError, TypeError, OSError) as failure:
        print(f"Job {job['id']} needs review: {failure}", flush=True)
        try:
            app.call("POST", path + "/flag", payload={"reason": str(failure)}, attempt=job["attempt"])
        except OperationError as flag_failure:
            print(f"Job {job['id']} could not enter review: {flag_failure}", flush=True)
        return False


def collect_finished(active, timeout=None):
    finished, remaining = wait(active, timeout=timeout, return_when=FIRST_COMPLETED)
    for task in finished:
        task.result()
    return remaining


def work_queue(app, proxmox, once):
    claim_options = {}
    if proxmox.linked_templates:
        claim_options["extra_headers"] = {
            "X-LabPool-Default-Template": str(proxmox.template),
            "X-LabPool-Linked-Templates": ",".join(map(str, sorted(proxmox.linked_templates))),
        }
    slots = 4 if proxmox.linked_templates else 1
    active = set()
    delay = 3
    unavailable = False
    with ThreadPoolExecutor(max_workers=slots) as executor:
        while True:
            if len(active) == slots:
                active = collect_finished(active)
            try:
                job = app.call("POST", "/worker/jobs/claim", payload=proxmox.available_vmids(), **claim_options)
            except OperationError as failure:
                if not unavailable or once:
                    print(f"VM job queue is unavailable: {failure}", flush=True)
                if once:
                    return 1
                unavailable = True
                time.sleep(delay)
                delay = min(delay * 2, 60)
                continue
            if unavailable:
                print("School app connection recovered", flush=True)
                unavailable = False
            delay = 3
            if once:
                return 0 if job is None or process_job(app, proxmox, job) else 1
            if job is None:
                if active:
                    active = collect_finished(active, timeout=3)
                else:
                    time.sleep(3)
                continue
            if job.get("linkedCreate") is True:
                active.add(executor.submit(process_job, app, proxmox, job))
            else:
                # Full copies and lifecycle operations use the serial lane, including with older apps.
                for task in active:
                    task.result()
                active.clear()
                process_job(app, proxmox, job)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--once", action="store_true", help="process at most one queued job")
    parser.add_argument("--check", action="store_true", help="read the template config without claiming any jobs")
    parser.add_argument("--preflight", action="store_true", help="check storage and Cloud-Init templates without claiming jobs")
    args = parser.parse_args()
    pve_token = Path(os.environ["PVE_TOKEN_FILE"]).read_text().strip()
    proxmox = Proxmox(Api(os.environ["PVE_URL"].rstrip("/") + "/api2/json", f"PVEAPIToken={pve_token}",
                          os.environ.get("PVE_CA_FILE")))
    if args.check:
        template = proxmox.get(proxmox.resource(proxmox.template) + "/config")
        print(f"Template VMID {proxmox.template} is readable; template={bool(template.get('template'))}")
        return 0
    if args.preflight:
        data = proxmox.preflight()
        print(json.dumps(data, ensure_ascii=False))
        return 0 if data["healthy"] else 1

    worker_token = Path(os.environ["LABPOOL_WORKER_TOKEN_FILE"]).read_text().strip()
    app = Api(os.environ["LABPOOL_APP_URL"], f"Bearer {worker_token}", os.environ.get("LABPOOL_APP_CA_FILE"), allow_local_http=True,
              server_code=os.environ.get("LABPOOL_SERVER_CODE", "default"))
    if not args.once:
        Thread(target=report_heartbeat, args=(app, proxmox, Event()), daemon=True).start()
    return work_queue(app, proxmox, args.once)


if __name__ == "__main__":
    raise SystemExit(main())
