package org.thehill.hill175.download;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.zip.ZipFile;

import static org.mockito.Mockito.*;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;

class StudentMapDownloadTest {
    @TempDir Path temp;
    private static final Instant START = Instant.parse("2026-10-01T12:00:00Z");

    @Test void ticketsExpireAtFifteenMinutesAndAuditCannotBeUsedAsBearer() throws Exception {
        Path file = temp.resolve("fingerprints.tsv");
        MapDownloadTickets store = new MapDownloadTickets(file);
        UUID player = UUID.randomUUID();
        var first = store.issue(player, START);
        var replacement = store.issue(player, START.plusSeconds(30));
        assertNotNull(store.lookup(first.token(), START.plusSeconds(30)));
        assertNotNull(store.lookup(replacement.token(), START.plusSeconds(929)));
        assertNull(store.lookup(replacement.token(), START.plusSeconds(930)));
        store.issue(player, START.plusSeconds(1800));
        assertThrows(IllegalStateException.class, () -> store.issue(player, START.plusSeconds(2700)));
        assertNotNull(store.issue(player, START.plusSeconds(3600)));
        String audit = Files.readString(file);
        assertTrue(audit.contains(player.toString()));
        assertTrue(audit.contains(first.fingerprint()));
        assertFalse(audit.contains(first.token()));
    }

    @Test void preparedExportIncludesOpaqueMarkerAndRejectsPrivateFilesSymlinksAndPlayerNbt() throws Exception {
        Path source = temp.resolve("prepared");
        Files.createDirectories(source.resolve("region"));
        levelDat(source, false);
        Files.writeString(source.resolve("region/r.0.0.mca"), "sample");
        Path output = temp.resolve("copy.zip");
        String fingerprint = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        String mapDigest = new PreparedWorldArchive(source).build(output, fingerprint);
        assertTrue(mapDigest.matches("[0-9a-f]{64}"));
        try (ZipFile zip = new ZipFile(output.toFile())) {
            assertTrue(zip.getComment().contains(mapDigest));
            assertTrue(zip.getComment().contains(fingerprint));
            assertNotNull(zip.getEntry("world/level.dat"));
            assertNotNull(zip.getEntry("world/region/r.0.0.mca"));
            assertTrue(new String(zip.getInputStream(zip.getEntry("world/.hill175-copy.txt")).readAllBytes()).contains(fingerprint));
            assertFalse(zip.stream().anyMatch(entry -> entry.getName().contains("playerdata")));
        }
        Files.writeString(source.resolve("region/r.0.0.mca"), "sample2");
        assertNotEquals(mapDigest, new PreparedWorldArchive(source).build(output, fingerprint));
        Files.createDirectories(source.resolve("playerdata"));
        Files.writeString(source.resolve("playerdata/uuid.dat"), "secret");
        assertThrows(IOException.class, () -> new PreparedWorldArchive(source).build(output, fingerprint));
        Files.delete(source.resolve("playerdata/uuid.dat"));
        Files.delete(source.resolve("playerdata"));
        levelDat(source, true);
        assertThrows(IOException.class, () -> new PreparedWorldArchive(source).build(output, fingerprint));
        levelDat(source, false);
        Path outside = temp.resolve("outside");
        Files.writeString(outside, "secret");
        try {
            Files.createSymbolicLink(source.resolve("region/leak"), outside);
            assertThrows(IOException.class, () -> new PreparedWorldArchive(source).build(output, fingerprint));
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException ignored) { }
    }

    @Test void anonymousAndMalformedRequestsCannotGetMap() throws Exception {
        Path source = temp.resolve("export");
        Files.createDirectories(source);
        levelDat(source, false);
        Path state = temp.resolve("state");
        Files.createDirectories(state);
        Path stale = state.resolve("prepared-map-orphan.zip");
        Path unrelated = state.resolve("retain.txt");
        Files.writeString(stale, "stale archive");
        Files.writeString(unrelated, "unrelated file");
        try (StudentMapDownloadService service = new StudentMapDownloadService(state,
                URI.create("https://downloads.example.test/student-map/"), 0, Player::isOnline, source(source))) {
            service.start();
            assertFalse(Files.exists(stale));
            assertTrue(Files.exists(unrelated));
            HttpClient client = HttpClient.newHttpClient();
            URI base = URI.create("http://127.0.0.1:" + service.port() + "/student-map/");
            for (String path : new String[]{"", "not-a-token", "%2f", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/archive?x=1"}) {
                var request = HttpRequest.newBuilder(base.resolve(path)).GET().build();
                var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                assertEquals(404, response.statusCode());
                assertEquals("no-store, max-age=0", response.headers().firstValue("cache-control").orElseThrow());
            }
            var response = client.send(HttpRequest.newBuilder(base).POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(405, response.statusCode());
        }
        assertThrows(IllegalArgumentException.class, () -> new StudentMapDownloadService(temp.resolve("state"),
                URI.create("http://downloads.example.test/student-map/"), 8791, player -> true, source(source)));
    }

    @Test void successfulArchiveTransferRecordsMapDigestAndActualServerBytesWithoutBearer() throws Exception {
        Path source = temp.resolve("approved");
        Files.createDirectories(source.resolve("region"));
        levelDat(source, false);
        Files.writeString(source.resolve("region/r.0.0.mca"), "approved-blocks");
        Path state = temp.resolve("state");
        UUID uuid = UUID.randomUUID();
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(uuid);
        try (StudentMapDownloadService service = new StudentMapDownloadService(state,
                URI.create("https://downloads.example.test/student-map/"), 0, ignored -> true, source(source))) {
            service.start();
            String declined = prompt(service, player);
            Player stranger = mock(Player.class);
            when(stranger.getUniqueId()).thenReturn(UUID.randomUUID());
            service.onCommand(stranger, null, "download", new String[]{"accept", declined});
            service.onCommand(player, null, "download", new String[]{"decline", declined});
            service.onCommand(player, null, "download", new String[]{"accept", declined});
            assertFalse(Files.exists(state.resolve("fingerprints.tsv")));
            String accepted = prompt(service, player);
            // One allocated Anvil sector with an uncompressed payload and room for a copy marker.
            byte[] edit = "my-new-build".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            byte[] region = new byte[3 * 4096];
            var chunk = java.nio.ByteBuffer.wrap(region);
            chunk.putInt(0, (2 << 8) | 1);
            chunk.position(8192);
            chunk.putInt(1 + edit.length).put((byte) 3).put(edit);
            region = StoneDownloadTest.withStoneSites(region);
            Path savedRegion = source.resolve("region/r.0.0.mca");
            Files.write(savedRegion, region);
            service.onCommand(player, null, "download", new String[]{"accept", accepted});
            ArgumentCaptor<Component> issued = ArgumentCaptor.forClass(Component.class);
            verify(player, timeout(10_000)).sendMessage(issued.capture());
            String text = PlainTextComponentSerializer.plainText().serialize(issued.getValue());
            String token = text.substring(text.lastIndexOf('/') + 1);
            assertEquals(43, token.length());
            URI base = URI.create("http://127.0.0.1:" + service.port() + "/student-map/");
            HttpClient client = HttpClient.newHttpClient();
            URI archive = base.resolve(token + "/archive");
            HttpResponse<byte[]> response = null;
            for (int attempt = 0; attempt < 100; attempt++) {
                response = client.send(HttpRequest.newBuilder(archive).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() == 200) break;
                assertEquals(503, response.statusCode());
                Thread.sleep(20);
            }
            assertNotNull(response);
            assertEquals(200, response.statusCode());
            var landing = client.send(HttpRequest.newBuilder(base.resolve(token)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, landing.statusCode());
            assertTrue(landing.body().contains("Your campus is ready"));
            assertTrue(landing.body().contains("/student-map/assets/download.css"));
            assertTrue(landing.body().contains(token + "/archive"));
            for (String asset : java.util.List.of("download.css", "sign-in.css", "Minecraft-Tenv2.woff2", "Minecraft-Seven_v2.woff", "NotoSans-Regular.woff2")) {
                var resource = client.send(HttpRequest.newBuilder(base.resolve("assets/" + asset)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, resource.statusCode());
                assertTrue(resource.body().length > 0);
            }
            Path archiveFile = Files.write(temp.resolve("personal.zip"), response.body());
            String fingerprint = Files.readString(state.resolve("fingerprints.tsv")).trim().split("\\t")[2];
            try (ZipFile zip = new ZipFile(archiveFile.toFile())) {
                byte[] exported = zip.getInputStream(zip.getEntry("world/region/r.0.0.mca")).readAllBytes();
                assertArrayEquals(edit, java.util.Arrays.copyOfRange(exported, 8197, 8197 + edit.length));
                byte[] mark = ("HILL175-COPY-V1:" + fingerprint).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                assertArrayEquals(mark, java.util.Arrays.copyOfRange(exported, exported.length - mark.length, exported.length));
                assertTrue(zip.getComment().contains(fingerprint));
                assertTrue(new String(zip.getInputStream(zip.getEntry("world/.hill175-copy.txt")).readAllBytes()).contains(fingerprint));
                assertNotNull(zip.getEntry("Hill Minecraft Edition Terms.txt"));
            }
            assertArrayEquals(region, Files.readAllBytes(savedRegion));
            assertEquals("no-store, max-age=0", response.headers().firstValue("cache-control").orElseThrow());
            String audit = Files.readString(state.resolve("transfers.tsv"));
            for (int attempt = 0; attempt < 100 && !audit.contains("\tCOMPLETED\t"); attempt++) {
                Thread.sleep(10);
                audit = Files.readString(state.resolve("transfers.tsv"));
            }
            assertTrue(audit.contains("\t" + DownloadTerms.ACCEPT_EVENT + "\t" + uuid + "\t" + fingerprint));
            assertTrue(audit.contains("\tISSUED\t" + uuid + "\t" + fingerprint + "\tPENDING\t0"));
            assertTrue(audit.contains("\tREADY\t" + uuid + "\t" + fingerprint));
            assertTrue(audit.contains("\tSTARTED\t" + uuid + "\t" + fingerprint));
            assertTrue(audit.matches("(?s).*\\tCOMPLETED\\t" + uuid + "\\t" + fingerprint
                    + "\\t[0-9a-f]{64}\\t" + response.body().length + "\\n.*"));
            assertFalse(audit.contains(token));
            assertFalse(Files.readString(state.resolve("fingerprints.tsv")).contains(token));
        }
    }

    @Test void bedrockAcceptButtonReturnsACopyableDownloadLink() throws Exception {
        Path campus = temp.resolve("campus");
        Files.createDirectories(campus.resolve("region"));
        levelDat(campus, false);
        Files.writeString(campus.resolve("region/r.0.0.mca"), "my campus");
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        var forms = mock(org.thehill.hill175.ui.BedrockForms.class);
        when(forms.isBedrock(player)).thenReturn(true);
        var accept = ArgumentCaptor.forClass(java.util.function.IntConsumer.class);
        when(forms.show(eq(player), anyString(), anyString(), eq(java.util.List.of("Accept", "Decline")), accept.capture(), any()))
                .thenReturn(true);
        var environment = java.util.Map.of("HILL175_AUTH_MODE", "microsoft",
                "HILL175_AUTH_PUBLIC_URL", "https://school.example.test", "HILL175_STUDENT_DOWNLOAD_PORT", "0");
        try (var service = StudentMapDownloadService.fromEnvironment(environment, temp, ignored -> true, source(campus)).orElseThrow()) {
            service.bedrockForms(forms);
            service.start();
            service.onCommand(player, null, "download", new String[0]);
            accept.getValue().accept(0);
            verify(forms, timeout(10_000)).showText(eq(player), eq("Personal campus download"), anyString(), argThat(fields ->
                    fields.size() == 1 && fields.getFirst().initial().matches("https://school\\.example\\.test/student-map/[A-Za-z0-9_-]{43}")),
                    any(), any());
        }
    }

    @Test void auditCapacityReservesRoomForAnActiveTransferOutcome() throws Exception {
        Path file = temp.resolve("reserved-audit.tsv");
        MapDownloadAudit audit = new MapDownloadAudit(file, 1024);
        UUID player = UUID.randomUUID();
        String fingerprint = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        String digest = "a".repeat(64);
        audit.append(START, "STARTED", player, fingerprint, digest, 0);
        boolean full = false;
        for (int attempt = 0; attempt < 10; attempt++) {
            try { audit.append(START, "READY", player, fingerprint, digest, 0); }
            catch (IOException expected) { full = true; break; }
        }
        assertTrue(full);
        audit.append(START, "COMPLETED", player, fingerprint, digest, 1234);
        assertTrue(Files.readString(file).contains("\tCOMPLETED\t"));
        assertTrue(Files.size(file) <= 1024);
    }

    @Test void auditFailureDoesNotExposeAWorkingLink() throws Exception {
        Path source = temp.resolve("approved");
        Files.createDirectories(source);
        levelDat(source, false);
        Path state = temp.resolve("state");
        Files.createDirectories(state);
        Path outside = temp.resolve("not-an-audit");
        Files.writeString(outside, "private");
        try {
            Files.createSymbolicLink(state.resolve("transfers.tsv"), outside);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException ignored) { return; }
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        try (StudentMapDownloadService service = new StudentMapDownloadService(state,
                URI.create("https://downloads.example.test/student-map/"), 0, ignored -> true, source(source))) {
            service.start();
            String accepted = prompt(service, player);
            service.onCommand(player, null, "download", new String[]{"accept", accepted});
            verify(player, timeout(10_000)).sendMessage(argThat((Component msg) -> PlainTextComponentSerializer.plainText().serialize(msg).startsWith("Could not prepare your campus")));
            verify(player, never()).sendMessage(argThat((Component msg) -> PlainTextComponentSerializer.plainText().serialize(msg).contains("https://")));
            assertEquals("private", Files.readString(outside));
        }
    }

    @Test void reservingATicketTouchesNoDiskAndPersistingWritesOnlyTheFingerprint() throws Exception {
        Path file = temp.resolve("fingerprints.tsv");
        MapDownloadTickets tickets = new MapDownloadTickets(file);
        UUID player = UUID.randomUUID();

        var ticket = tickets.reserve(player, START);

        assertFalse(Files.exists(file));
        assertNotNull(tickets.lookup(ticket.token(), START));
        tickets.persist(ticket);
        String record = Files.readString(file);
        assertTrue(record.contains(ticket.fingerprint()));
        assertTrue(record.contains(player.toString()));
        assertFalse(record.contains(ticket.token()));
    }

    @Test void cancellingAReservationFreesTheQuotaWithoutACooldownButRevokingStartsOne() throws Exception {
        MapDownloadTickets tickets = new MapDownloadTickets(temp.resolve("fingerprints.tsv"));
        UUID player = UUID.randomUUID();
        var first = tickets.reserve(player, START);
        tickets.reserve(player, START);
        tickets.reserve(player, START);
        assertThrows(IllegalStateException.class, () -> tickets.reserve(player, START));

        tickets.cancel(first.token());

        assertNull(tickets.lookup(first.token(), START));
        var replacement = tickets.reserve(player, START);
        tickets.revoke(replacement.token());
        assertThrows(IllegalStateException.class, () -> tickets.reserve(player, START));
    }

    @Test void lookupNeverWaitsForTheStateLockAndRejectsExpiredTicketsWithoutPurging() throws Exception {
        MapDownloadTickets tickets = new MapDownloadTickets(temp.resolve("fingerprints.tsv"));
        var ticket = tickets.reserve(UUID.randomUUID(), START);
        var lockHeld = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (tickets) {
                lockHeld.countDown();
                try { release.await(10, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            }
        });
        holder.start();
        try {
            assertTrue(lockHeld.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var valid = java.util.concurrent.CompletableFuture.supplyAsync(() -> tickets.lookup(ticket.token(), START.plusSeconds(60)));
            assertNotNull(valid.get(2, java.util.concurrent.TimeUnit.SECONDS), "lookup does not queue behind the state lock");
            var expired = java.util.concurrent.CompletableFuture.supplyAsync(() -> tickets.lookup(ticket.token(), ticket.expires()));
            assertNull(expired.get(2, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            release.countDown();
            holder.join();
        }
    }

    @Test void acceptingDoesAllBlockingWorkOnABuilderThreadAndTheLinkArrivesAfterwards() throws Exception {
        Path live = temp.resolve("campus");
        Files.createDirectories(live.resolve("region"));
        levelDat(live, false);
        Files.writeString(live.resolve("region/r.0.0.mca"), "my campus");
        Path state = temp.resolve("state");
        Thread caller = Thread.currentThread();
        var copyStarted = new java.util.concurrent.CountDownLatch(1);
        var releaseCopy = new java.util.concurrent.CountDownLatch(1);
        var prepareThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var copyThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
        StudentMapDownloadService.CampusSource slow = new StudentMapDownloadService.CampusSource() {
            public String ownedCampus(Player owner) { return owner.getUniqueId().toString(); }
            public StudentMapDownloadService.SnapshotCopy snapshot(Player owner, String campus, Path destination) {
                throw new AssertionError("the two phase entry point is used");
            }
            @Override public StudentMapDownloadService.SnapshotPlan prepare(Player owner, String campus) {
                prepareThread.set(Thread.currentThread());
                return destination -> {
                    copyThread.set(Thread.currentThread());
                    copyStarted.countDown();
                    try { releaseCopy.await(10, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                    Files.copy(live.resolve("level.dat"), destination.resolve("level.dat"));
                    Files.createDirectory(destination.resolve("region"));
                    Files.copy(live.resolve("region/r.0.0.mca"), destination.resolve("region/r.0.0.mca"));
                    return () -> { };
                };
            }
        };
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        try (StudentMapDownloadService service = new StudentMapDownloadService(state,
                URI.create("https://downloads.example.test/student-map/"), 0, ignored -> true, slow)) {
            service.start();
            String accepted = prompt(service, player);

            service.onCommand(player, null, "download", new String[]{"accept", accepted});

            assertSame(caller, prepareThread.get(), "the world save step stays on the calling (game) thread");
            assertTrue(copyStarted.await(10, java.util.concurrent.TimeUnit.SECONDS));
            assertNotSame(caller, copyThread.get());
            assertEquals("hill175-map-build", copyThread.get().getName());
            verify(player, never()).sendMessage(any(Component.class));
            assertTrue(Files.exists(state.resolve("fingerprints.tsv")), "the fingerprint record was written before the copy began");
            releaseCopy.countDown();
            verify(player, timeout(10_000)).sendMessage(any(Component.class));
        } finally {
            releaseCopy.countDown();
        }
    }

    @Test void aSnapshotPreparationFailureIsAuditedOffTheCallingThreadAndReportedToThePlayer() throws Exception {
        Path state = temp.resolve("state");
        StudentMapDownloadService.CampusSource failing = new StudentMapDownloadService.CampusSource() {
            public String ownedCampus(Player owner) { return owner.getUniqueId().toString(); }
            public StudentMapDownloadService.SnapshotCopy snapshot(Player owner, String campus, Path destination) { throw new AssertionError(); }
            @Override public StudentMapDownloadService.SnapshotPlan prepare(Player owner, String campus) throws IOException {
                throw new IOException("Paper could not save your campus for download.");
            }
        };
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        try (StudentMapDownloadService service = new StudentMapDownloadService(state,
                URI.create("https://downloads.example.test/student-map/"), 0, ignored -> true, failing)) {
            service.start();
            String accepted = prompt(service, player);

            service.onCommand(player, null, "download", new String[]{"accept", accepted});

            verify(player).sendMessage(argThat((Component msg) -> PlainTextComponentSerializer.plainText().serialize(msg).startsWith("Could not prepare your campus")));
            Path transfers = state.resolve("transfers.tsv");
            for (int attempt = 0; attempt < 200 && !(Files.exists(transfers) && Files.readString(transfers).contains("\tBUILD_FAILED\t")); attempt++) {
                Thread.sleep(25);
            }
            String audit = Files.readString(transfers);
            assertTrue(audit.contains("\t" + DownloadTerms.ACCEPT_EVENT + "\t"));
            assertTrue(audit.contains("\tBUILD_FAILED\t"));
            verify(player, never()).sendMessage(argThat((Component msg) -> PlainTextComponentSerializer.plainText().serialize(msg).contains("https://")));
        }
    }

    private String prompt(StudentMapDownloadService service, Player player) {
        clearInvocations(player);
        service.onCommand(player, null, "download", new String[0]);
        var buttons = ArgumentCaptor.forClass(Component.class);
        verify(player).sendMessage(buttons.capture());
        var click = (net.kyori.adventure.text.event.ClickEvent.Payload.Text) buttons.getValue().clickEvent().payload();
        clearInvocations(player);
        return click.value().split(" ")[2];
    }

    private StudentMapDownloadService.CampusSource source(Path live) {
        return new StudentMapDownloadService.CampusSource() {
            public String ownedCampus(Player owner) { return owner.getUniqueId().toString(); }
            public StudentMapDownloadService.SnapshotCopy snapshot(Player owner, String campus, Path destination) throws IOException {
                assertEquals(owner.getUniqueId().toString(), campus);
                Files.copy(live.resolve("level.dat"), destination.resolve("level.dat"));
                Files.createDirectory(destination.resolve("region"));
                Files.copy(live.resolve("region/r.0.0.mca"), destination.resolve("region/r.0.0.mca"));
                return () -> { };
            }
        };
    }

    private void levelDat(Path source, boolean includePlayer) throws IOException {
        try (DataOutputStream output = new DataOutputStream(Files.newOutputStream(source.resolve("level.dat")))) {
            output.writeByte(10);
            output.writeShort(0);
            if (includePlayer) {
                output.writeByte(10);
                output.writeShort(6);
                output.writeBytes("Player");
                output.writeByte(0);
            }
            output.writeByte(0);
        }
    }
}
