#!/usr/bin/env python3
"""Enroll one online Minecraft Java account for an explicit Hill175 link-only preview."""

import argparse
import base64
from contextlib import contextmanager
import getpass
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import stat
import subprocess
import sys
from urllib.request import HTTPRedirectHandler, build_opener
from uuid import UUID
import warnings


CREDENTIAL = 'preview-operator.properties'
USERNAME = re.compile(r'[A-Za-z0-9_]{1,16}')
PROFILE_ID = re.compile(r'[0-9a-fA-F]{32}')


class EnrollmentError(Exception):
    pass


class EnrollmentParser(argparse.ArgumentParser):
    def error(self, message):
        # Do not echo unexpected arguments; enrollment secrets never belong on the command line.
        self.print_usage(sys.stderr)
        self.exit(2, 'Invalid arguments. Use --help for usage; never pass a password on the command line.\n')


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def online_uuid(value):
    account = UUID(value)
    if account.version != 4:
        raise ValueError('Not a version 4 UUID')
    return account


def lookup_profile(identity):
    requested_id = None
    if USERNAME.fullmatch(identity):
        url = f'https://api.minecraftservices.com/minecraft/profile/lookup/name/{identity}'
    else:
        try:
            requested_id = online_uuid(identity)
            if str(requested_id) != identity:
                raise ValueError('Not canonical')
        except ValueError:
            raise EnrollmentError('Enter a canonical lowercase UUID or the exact Java username.') from None
        url = f'https://sessionserver.mojang.com/session/minecraft/profile/{requested_id.hex}'

    try:
        with build_opener(NoRedirect()).open(url, timeout=10) as response:
            if response.status != 200:
                raise ValueError('Unsuccessful response')
            data = response.read(16_385)
            if len(data) > 16_384:
                raise ValueError('Oversized response')
            profile = json.loads(data)
        name, profile_id = profile['name'], profile['id']
        if not USERNAME.fullmatch(name) or not PROFILE_ID.fullmatch(profile_id):
            raise ValueError('Invalid profile')
        account = online_uuid(profile_id)
        if requested_id is not None and account != requested_id:
            raise ValueError('UUID mismatch')
        if requested_id is None and name != identity:
            raise EnrollmentError('Use the exact capitalization of the Minecraft Java username.')
    except (OSError, ValueError, KeyError, TypeError):
        raise EnrollmentError('Could not verify that account through the official Minecraft profile service.') from None
    return account, name


def check_kind(info, kind):
    reparse_point = getattr(info, 'st_file_attributes', 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT
    if reparse_point or not kind(info.st_mode):
        raise EnrollmentError('Runtime paths and the credential must not be symlinks, junctions, or special files.')


@contextmanager
def credential_directory(runtime):
    directory = runtime / 'plugins' / 'Hill175'
    if os.name == 'nt':
        for path in (*reversed(directory.parents), directory):
            check_kind(path.lstat(), stat.S_ISDIR)
        check_kind((runtime / 'server.properties').lstat(), stat.S_ISREG)
        yield directory, None
        return

    # Pin the directory and refuse symlinks at every step, not only at the final filename.
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    fd = os.open(directory.anchor, flags)
    try:
        for name in runtime.parts[1:]:
            child = os.open(name, flags, dir_fd=fd)
            os.close(fd)
            fd = child
        check_kind(os.stat('server.properties', dir_fd=fd, follow_symlinks=False), stat.S_ISREG)
        for name in ('plugins', 'Hill175'):
            child = os.open(name, flags, dir_fd=fd)
            os.close(fd)
            fd = child
        yield Path('.'), fd
    finally:
        os.close(fd)


def check_target(target, directory_fd, replace):
    try:
        info = os.stat(target, dir_fd=directory_fd, follow_symlinks=False)
    except FileNotFoundError:
        return
    check_kind(info, stat.S_ISREG)
    if not replace:
        raise EnrollmentError('A credential already exists. Use --replace to replace it deliberately.')


def restrict_windows_file(path):
    # Windows chmod only controls the read-only bit. Restrict the DACL before writing any data.
    system_root = os.environ.get('SystemRoot')
    if not system_root:
        raise EnrollmentError('Could not locate the Windows security tools.')
    system = Path(system_root) / 'System32'
    identity = subprocess.run(
        [system / 'whoami.exe', '/user', '/fo', 'csv', '/nh'],
        capture_output=True, check=True, timeout=10,
    )
    sid = re.search(rb'"(S-\d+(?:-\d+)+)"\s*$', identity.stdout)
    if sid is None:
        raise EnrollmentError('Could not determine the Windows operator SID.')
    subprocess.run(
        [system / 'icacls.exe', path, '/inheritance:r', '/grant:r', f'*{sid[1].decode("ascii")}:(F)'],
        capture_output=True, check=True, timeout=10,
    )


def write_credential(directory, directory_fd, contents, replace):
    target = directory / CREDENTIAL
    temporary = directory / f'.preview-operator-{secrets.token_hex(16)}.tmp'
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, 'O_NOFOLLOW', 0)
    fd = os.open(temporary, flags, mode=0o600, dir_fd=directory_fd)
    try:
        with os.fdopen(fd, 'w', encoding='utf-8', newline='\n') as output:
            if os.name == 'nt':
                restrict_windows_file(temporary)
            else:
                os.fchmod(output.fileno(), 0o600)
            output.write(contents)
            output.flush()
            os.fsync(output.fileno())
        check_target(target, directory_fd, replace)
        if replace:
            os.replace(temporary, target, src_dir_fd=directory_fd, dst_dir_fd=directory_fd)
        else:
            # Linking is atomic and fails if another enrollment already created the target.
            os.link(temporary, target, src_dir_fd=directory_fd, dst_dir_fd=directory_fd)
    finally:
        try:
            os.unlink(temporary, dir_fd=directory_fd)
        except FileNotFoundError:
            pass  # os.replace moved the temporary file.


def read_password():
    with warnings.catch_warnings():
        # Treat a terminal/echo-control failure as fatal, not permission to read visibly.
        warnings.simplefilter('error', getpass.GetPassWarning)
        first = getpass.getpass('New unique password (do not reuse another password): ')
        second = getpass.getpass('Confirm new password: ')
    if not 14 <= len(first) <= 128 or any(not ' ' <= char <= '~' for char in first):
        raise EnrollmentError('Use 14–128 printable ASCII characters.')
    if first != second:
        raise EnrollmentError('Passwords did not match.')
    return first.encode('ascii')


def main():
    parser = EnrollmentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument('--runtime', required=True, type=Path, help='existing Paper working directory')
    parser.add_argument('--replace', action='store_true', help='replace an existing credential')
    args = parser.parse_args()
    try:
        if not all(stream.isatty() for stream in (sys.stdin, sys.stdout, sys.stderr)):
            raise EnrollmentError('Enrollment requires an interactive terminal.')
        runtime = Path(os.path.abspath(args.runtime))
        with credential_directory(runtime) as (directory, directory_fd):
            check_target(directory / CREDENTIAL, directory_fd, args.replace)
            identity = input('Online Minecraft Java UUID or exact username: ')
            account, name = lookup_profile(identity)
            print(f'Online Minecraft Java account: {name} ({account})')
            print(f'Paper runtime: {runtime}')
            if input('Enroll this account for the explicit link-only preview? Type yes: ') != 'yes':
                raise EnrollmentError('Enrollment cancelled.')
            password = read_password()
            salt = secrets.token_bytes(16)
            digest = hashlib.pbkdf2_hmac('sha256', password, salt, 310_000, 32)
            del password
            contents = f'{account}\n{base64.b64encode(salt).decode("ascii")}\n{base64.b64encode(digest).decode("ascii")}\n'
            write_credential(directory, directory_fd, contents, args.replace)
    except EnrollmentError as error:
        parser.exit(1, f'Enrollment refused: {error}\n')
    except (EOFError, KeyboardInterrupt, getpass.GetPassWarning):
        parser.exit(1, '\nEnrollment cancelled; interactive hidden input is required.\n')
    except (OSError, subprocess.SubprocessError):
        parser.exit(1, 'Enrollment failed: check that the Paper runtime and Hill175 directory exist, '
                       'are not symlinked, and permit secure credential creation.\n')
    print('Preview administrator enrolled for the next login; no restart is needed.')


if __name__ == '__main__':
    main()
