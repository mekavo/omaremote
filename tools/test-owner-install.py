#!/usr/bin/env python3
"""Installer/launcher checks with a disposable HOME and stubbed service manager."""
import filecmp
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile


def main():
    repository = Path(__file__).resolve().parent.parent
    with tempfile.TemporaryDirectory(prefix="omaremote-install-") as temporary:
        directory = Path(temporary)
        home = directory / "home with spaces"
        home.mkdir()
        stubs = directory / "stubs"
        stubs.mkdir()
        calls = directory / "service-calls"
        for name, script in {
            "cargo": '''#!/usr/bin/env bash
set -eu
target=
directory=
while (( $# )); do
    case $1 in
        --target) target=$2; shift ;;
        --target-dir) directory=$2; shift ;;
    esac
    shift
done
[[ -n $directory ]]
if [[ -n $target ]]; then
    mkdir -p "$directory/$target/release"
    cp "$OMAREMOTE_INSTALL_TEST_REPO/linux-server/target/release/omaremote-host" "$directory/$target/release/"
else
    [[ $directory == "$OMAREMOTE_INSTALL_TEST_REPO/linux-server/target" ]]
fi
''',
            "systemctl": '''#!/usr/bin/env bash
if [[ $* == *"restart omaremote-host.service"* ]]; then
    for component in omaremote-media.py omaremote-session.py omaremote-lock-adapter.py omarchy-lock/RemoteUnlock.qml desktop/managed_display.py desktop/omarchy_workspaces.py desktop/omarchy_workspace_policy.py desktop/display_worker.py desktop/session_shade.py desktop/SessionShade.qml desktop/omaremote-emblem.png; do
        [[ -s "$HOME/.local/lib/omaremote/$component" ]] || exit 71
    done
    cmp -s "$HOME/.local/lib/omaremote/omaremote-media.py" "$OMAREMOTE_INSTALL_TEST_REPO/linux-server/media/omaremote-media.py" || exit 72
fi
printf "%s\\n" "$*" >> "$OMAREMOTE_INSTALL_TEST_LOG"
''',
            "install": '''#!/usr/bin/env bash
if [[ ${OMAREMOTE_INSTALL_TEST_FAIL_MEDIA:-0} == 1 && ${!#} == */omaremote-media.py.new ]]; then exit 73; fi
if [[ ${OMAREMOTE_INSTALL_TEST_FAIL_SESSION:-0} == 1 && ${!#} == */omaremote-session.py.new ]]; then exit 74; fi
if [[ ${OMAREMOTE_INSTALL_TEST_FAIL_DISPLAY:-0} == 1 && ${!#} == */desktop/display_worker.py.new ]]; then exit 75; fi
exec /usr/bin/install "$@"
''',
        }.items():
            path = stubs / name
            path.write_text(script)
            path.chmod(0o755)
        environment = os.environ.copy()
        environment.pop("OMAREMOTE_SHADE_VISUAL", None)
        environment.update(HOME=str(home), PATH=str(stubs) + os.pathsep + environment["PATH"],
                           OMAREMOTE_INSTALL_TEST_LOG=str(calls), OMAREMOTE_INSTALL_TEST_REPO=str(repository))
        installer = repository / "bin/omaremote-host"

        def install(succeeds=True):
            result = subprocess.run(["bash", str(installer), "install"], env=environment,
                                    capture_output=True, timeout=20)
            assert (result.returncode == 0) == succeeds, (
                f"Unexpected isolated installer result ({result.returncode}): "
                + result.stderr.decode(errors="replace").strip()
            )

        install()
        generated_unit=(home / ".config/systemd/user/omaremote-host.service").read_text()
        assert "--enable-adaptive-layout" not in generated_unit, "Experimental sizing must not change the stable installation path"
        assert "--display-helper" in generated_unit and "desktop/display_worker.py" in generated_unit
        assert "RestartPreventExitStatus=78" in generated_unit, "Unresolved recovery must not cause an automatic lock/restart loop"
        assert "Environment=OMAREMOTE_SHADE_ENABLED=0" in generated_unit, "Shade prototype must stay opt-in"
        assert "Environment=OMAREMOTE_SHADE_VISUAL=1" in generated_unit, "Visual opt-out must be explicit"
        assert "--private-console-lab" not in generated_unit, "Experimental private mode must remain disabled"
        for name in ("session_shade.py", "SessionShade.qml"):
            assert filecmp.cmp(home / ".local/lib/omaremote/desktop" / name, repository / "linux-server/desktop" / name, shallow=False)
        assert filecmp.cmp(home / ".local/lib/omaremote/desktop/omaremote-emblem.png", repository / "android-client/app/src/main/res/drawable-nodpi/omaremote_emblem.png", shallow=False)
        binary = home / ".local/lib/omaremote/omaremote-host"
        assert filecmp.cmp(binary, repository / "linux-server/target/release/omaremote-host", shallow=False)
        script = home / ".local/lib/omaremote/omaremote-owner.py"
        assert filecmp.cmp(script, repository / "tools/omaremote-owner.py", shallow=False)
        launcher = home / ".local/bin/omaremote"
        desktop = home / ".local/share/applications/omaremote-host.desktop"
        unit = home / ".config/systemd/user/omaremote-host.service"
        auth_unit = home / ".config/systemd/user/omaremote-auth.service"
        for command in (["bash", "-n", str(launcher)], [str(launcher), "--self-test"],
                        ["desktop-file-validate", str(desktop)],
                        ["systemd-analyze", "--user", "verify", str(unit), str(auth_unit)]):
            result = subprocess.run(command, env=environment, capture_output=True, timeout=15)
            assert result.returncode == 0, "Generated launcher/desktop/unit check failed"
        assert 'Exec="' + str(launcher) + '"' in desktop.read_text()
        assert (home / ".local/share/icons/hicolor/256x256/apps/omaremote-host.png").is_file()
        private_temp = home / ".config/omaremote/tmp"
        assert private_temp.stat().st_mode & 0o777 == 0o700
        for service in (unit, auth_unit):
            definition = service.read_text()
            assert "WantedBy=graphical-session.target" in definition
            assert "PartOf=graphical-session.target" in definition
            assert "After=graphical-session.target" not in definition
        assert "reenable omaremote-auth.service omaremote-host.service" in calls.read_text()
        assert "restart omaremote-host.service" in calls.read_text()
        assert "restart omaremote-auth.service" in calls.read_text()
        assert "NoNewPrivileges=yes" in unit.read_text()
        session_launcher = home / '.local/lib/omaremote/omaremote-session.py'
        assert filecmp.cmp(session_launcher, repository / 'tools/omaremote-session.py', shallow=False)
        assert 'ExecStart=/usr/bin/python3 ' in unit.read_text()
        assert 'ExecStopPost=/usr/bin/python3 ' in unit.read_text()
        for component in ('managed_display.py', 'omarchy_workspaces.py', 'omarchy_workspace_policy.py', 'display_worker.py'):
            assert filecmp.cmp(home / '.local/lib/omaremote/desktop' / component,
                               repository / 'linux-server/desktop' / component, shallow=False)
        assert "NoNewPrivileges=no" in auth_unit.read_text() and "--auth-broker" in auth_unit.read_text()

        handoff = directory / "handoff"
        handoff.mkdir()
        subprocess.run(["bash", str(repository / "tools/stage-host-preview.sh"), str(handoff)],
                       env=environment, check=True, timeout=30)
        subprocess.run(["sha256sum", "--strict", "--check", "SHA256SUMS"],
                       cwd=handoff, check=True, timeout=15)
        bundle = handoff / "bundle"
        bundle.mkdir()
        with tarfile.open(handoff / "omaremote-host-x86_64.tar.gz") as archive:
            archive.extractall(bundle, filter="data")
        cargo_stub = (stubs / "cargo").read_text()
        (stubs / "cargo").write_text("#!/usr/bin/env bash\nexit 76\n")
        prebuilt = ["bash", str(bundle / "bin/omaremote-host"), "install-prebuilt"]
        subprocess.run(prebuilt, env=environment, check=True, capture_output=True, timeout=20)
        assert filecmp.cmp(binary, bundle / "linux-server/target/release/omaremote-host", shallow=False)
        with (bundle / "linux-server/target/release/omaremote-host").open("ab") as corrupt:
            corrupt.write(b"corrupted")
        calls.write_text("")
        result = subprocess.run(prebuilt, env=environment, capture_output=True, timeout=20)
        assert result.returncode != 0 and b"FAILED" in result.stdout
        assert calls.read_text() == ""
        assert filecmp.cmp(binary, repository / "linux-server/target/release/omaremote-host", shallow=False)
        (stubs / "cargo").write_text(cargo_stub)

        environment['OMAREMOTE_ENABLE_ADAPTIVE_LAYOUT']='1'
        install()
        assert '--enable-adaptive-layout' not in unit.read_text(), 'Retired adaptive sizing leaked into public service'
        environment.pop('OMAREMOTE_ENABLE_ADAPTIVE_LAYOUT')

        # Invalid private temp paths must never reach a service restart.
        calls.write_text("")
        private_temp.chmod(0o755)
        install(succeeds=False)
        assert calls.read_text() == ""
        private_temp.rmdir()
        private_temp.symlink_to(directory, target_is_directory=True)
        install(succeeds=False)
        assert calls.read_text() == ""
        private_temp.unlink()
        private_temp.mkdir(mode=0o700)

        # A failed media publish must not activate a partially installed host.
        calls.write_text("")
        environment['OMAREMOTE_INSTALL_TEST_FAIL_MEDIA'] = '1'
        install(succeeds=False)
        assert calls.read_text() == "", "Service activated after media install failure"
        del environment['OMAREMOTE_INSTALL_TEST_FAIL_MEDIA']

        calls.write_text('')
        environment['OMAREMOTE_INSTALL_TEST_FAIL_SESSION'] = '1'
        install(succeeds=False)
        assert calls.read_text() == '', 'Service activated without its desktop-session guard'
        del environment['OMAREMOTE_INSTALL_TEST_FAIL_SESSION']

        calls.write_text('')
        environment['OMAREMOTE_INSTALL_TEST_FAIL_DISPLAY'] = '1'
        install(succeeds=False)
        assert calls.read_text() == '', 'Service activated without its display worker'
        del environment['OMAREMOTE_INSTALL_TEST_FAIL_DISPLAY']

        result = subprocess.run(["bash", str(installer), "uninstall"], env=environment,
                                capture_output=True, timeout=10)
        assert result.returncode == 0
        assert not any(path.exists() for path in (binary, script, launcher, desktop, unit, auth_unit, session_launcher))
        assert not (home / '.local/lib/omaremote/desktop/display_worker.py').exists()
        assert (home / ".config/omaremote/host-key.pem").is_file(), "Uninstall must retain identity"
        print("PASS: isolated install/uninstall, components before activation, failed-media activation refusal, spaced paths, launcher, desktop/unit parsers, private temp rejection; no live service calls")


if __name__ == "__main__":
    main()
