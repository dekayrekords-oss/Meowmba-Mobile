package com.example.meowmba;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.util.Log;
import androidx.test.platform.app.InstrumentationRegistry;
import com.example.meowmba.core.agent.runtime.*;
import com.example.meowmba.core.agent.tools.*;
import com.example.meowmba.core.audio.WhistleAsrEngine;
import com.example.meowmba.core.audio.WhistleModelStore;
import com.example.meowmba.core.database.MeowmbaDatabase;
import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import kotlin.Result;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlin.jvm.functions.Function1;
import org.json.JSONObject;

/**
 * File-only acceptance against the actual, unmodified shrunk release APK.
 * Java calls the retained application APIs directly: Kotlin utility facades and
 * AndroidJUnitRunner's tracing helpers can legitimately disappear under R8.
 * This harness does not require extra production keep rules to run.
 */
public final class Cleanup215ReleaseSmokeInstrumentation extends Instrumentation {
    private int tests;
    private int failures;
    private Bundle arguments;
    private String serializedTaskPayload;
    private AgentTask decodedTask;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        arguments = args == null ? new Bundle() : args;
        InstrumentationRegistry.registerInstance(this, arguments);
        start();
    }

    @Override public void onStart() {
        check("Room schema and task context", this::persistence);
        check("Kotlin serialization", this::serialization);
        check("Retained SDK and protobuf", () -> new Cleanup214RuntimeDeviceTest().retainedInferenceLibrariesAndLiteProtobufResolve());
        check("Native CPU and loaders", () -> new NativeCompatibility151DeviceTest().baselineProbeAndImageRuntimeLoadOnDevice());
        check("Image JNI exports", () -> new ImageNativeDeviceTest().allImageEntryPointsResolve());
        check("Whistle and Needle fixture", this::speechAndText);
        Bundle result = new Bundle();
        result.putInt("tests", tests);
        result.putInt("failures", failures);
        result.putString("stream", failures == 0 ? "\nOK (" + tests + " checks)\n" : "\nFAILED (" + failures + " checks)\n");
        finish(failures == 0 ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private void persistence() throws Exception {
        Context context = getTargetContext();
        require("com.meow.meowmba".equals(context.getPackageName()), "Wrong release target package");
        require("com.meow.meowmba".equals(arguments.getString("expectedPackage")), "Release package must be explicit");
        require((context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0, "Target must be minified, non-debuggable release");
        MeowmbaDatabase db = MeowmbaDatabase.Companion.getDatabase(context);
        try {
            require(db.getOpenHelper().getWritableDatabase().getVersion() == 16, "Room schema version");
            Object[] daos = {db.companionTaskDao(), db.northStarDao(), db.flowDao(), db.lifeJournalDao(),
                db.messageDao(), db.memoryDao(), db.auditDao(), db.routineDao(), db.projectDao(),
                db.characterDao(), db.agenticGoalDao(), db.agenticEventDao(), db.connectionProfileDao(), db.capabilityDao()};
            for (Object dao : daos) require(dao != null, "Missing DAO");
            AgentTask input = task("cleanup215-task");
            RoomTaskJournal journal = new RoomTaskJournal(db.companionTaskDao());
            await(Unit.class, c -> journal.write(input, c));
            List<?> entries = await(List.class, journal::read);
            AgentTask saved = null;
            for (Object entry : entries) if (input.getId().equals(((AgentTask) entry).getId())) saved = (AgentTask) entry;
            require(saved != null, "Task journal round trip");
            require(input.getResult().equals(saved.getResult()), "Task result retained");
            require(input.getProjectId().equals(saved.getProjectId()), "Task project retained");
            require(input.getConversationId().equals(saved.getConversationId()), "Task conversation retained");
            require(saved.getArgs().isEmpty(), "Private task arguments omitted from history");
            CompanionTaskRecord record = await(CompanionTaskRecord.class, c -> db.companionTaskDao().find(input.getId(), c));
            require(record != null, "Serialized task record retained");
            serializedTaskPayload = record.getPayload();
            decodedTask = saved;
            await(Unit.class, c -> journal.remove(input.getId(), c));
        } finally { db.close(); }
    }

    private static AgentTask task(String id) {
        return new AgentTask(id, "research", "web.search", "Preserve result", Collections.singletonMap("query", "roundtrip"),
            TaskStatus.COMPLETED, null, System.currentTimeMillis(), null, null, "kept", Collections.emptyList(),
            12L, 34L, null, ToolOutcome.RESULT, false, false, false);
    }

    private void serialization() throws Exception {
        // Exercise Kotlin serialization inside the production journal. Direct
        // test-APK calls to optimized SDK methods need not retain their original
        // generic signatures. Android's independent parser checks the stored wire
        // format, and the journal's decoded object proves the production reader.
        require(serializedTaskPayload != null && decodedTask != null, "Production serializer round trip required");
        JSONObject json = new JSONObject(serializedTaskPayload);
        require(json.getString("id").equals(decodedTask.getId()), "JSON identity");
        require(json.getString("status").equals(decodedTask.getStatus().name()), "JSON status");
        require(json.getString("result").equals(decodedTask.getResult()), "JSON result");
        require(json.getLong("projectId") == decodedTask.getProjectId(), "JSON project");
        require(json.getLong("conversationId") == decodedTask.getConversationId(), "JSON conversation");
        require(json.getJSONObject("args").length() == 0, "Serialized private arguments omitted");
    }

    private void speechAndText() throws Exception {
        Context context = getTargetContext();
        File verified = await(File.class, new WhistleModelStore(context)::validatedModelFile);
        require(verified != null, "Pinned Whistle model must be provisioned");
        short[] pcm = wavePcm(Files.readAllBytes(new File(context.getCacheDir(), "whistle212-fixture.wav").toPath()));
        List<String> issues = new ArrayList<>();
        WhistleAsrEngine speech = new WhistleAsrEngine(context, () -> "Meowmba\nMeow\nLOOI", issue -> { issues.add(issue); return Unit.INSTANCE; });
        String first = await(String.class, c -> speech.transcribe(pcm, c));
        require(first != null && first.toLowerCase(Locale.ROOT).contains("blue"), "Synthetic speech decoded");

        ToolDefinition definition = new ToolDefinition("memory.save", "Save memory", "Save a memory",
            Collections.singletonMap("text", "string"), Collections.emptySet(), RiskLevel.SAFE,
            Collections.singleton(ToolEnvironment.PHONE), ConfirmationPolicy.NONE, 30_000L, true);
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool() {
            @Override public ToolDefinition getDefinition() { return definition; }
            @Override public Object execute(Map<String, String> args, Continuation<? super ToolResult> continuation) {
                throw new AssertionError("Device acceptance must never execute tools");
            }
        });
        File textModel = new File(context.getFilesDir(), "models/needle3.cact");
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(textModel.toPath()));
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        require("c9d915eca282ed42d1a09b143b592adb4cc6744ffe2d294adf5cfc5548170c38".contentEquals(hex), "Pinned Needle model");
        List<NeedleStatus> states = new ArrayList<>();
        Function1<NeedleStatus, Unit> status = value -> { states.add(value); return Unit.INSTANCE; };
        NeedleAgentBrain text = null;
        // Invoke Kotlin's retained public default constructor from Java, so the
        // production constructor resolves its own native loader/dispatcher.
        for (Constructor<?> ctor : NeedleAgentBrain.class.getConstructors()) {
            if (ctor.getParameterTypes().length == 6) text = (NeedleAgentBrain) ctor.newInstance(textModel, null, null, status, 6, null);
        }
        require(text != null, "Needle default constructor retained");
        final NeedleAgentBrain brain = text;
        AgentRouter.AgentIntent intent = await(AgentRouter.AgentIntent.class, c -> brain.route("Remember that my favorite color is blue", registry, c));
        require(intent != null && "memory.save".equals(intent.getToolId()), "Text tool proposal");
        String second = await(String.class, c -> speech.transcribe(pcm, c));
        require(second != null && second.toLowerCase(Locale.ROOT).contains("blue"), "Speech after text routing");
        AgentRouter.AgentIntent again = await(AgentRouter.AgentIntent.class, c -> brain.route("Remember that my favorite color is blue", registry, c));
        require(again != null && "memory.save".equals(again.getToolId()), "Text routing after speech");
        int idle = 0;
        for (NeedleStatus state : states) if (state == NeedleStatus.IDLE) idle++;
        require(idle == 2, "Both text calls finished");
        require("".equals(await(String.class, c -> speech.transcribe(new short[16_000], c))), "Silence ignored");
        require(issues.isEmpty(), "No speech fallback required");
    }

    private static short[] wavePcm(byte[] bytes) {
        require(bytes.length >= 12 && "RIFF".equals(new String(bytes, 0, 4, StandardCharsets.US_ASCII))
            && "WAVE".equals(new String(bytes, 8, 4, StandardCharsets.US_ASCII)), "WAV header");
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        boolean valid = false;
        for (int offset = 12; offset + 8 <= bytes.length;) {
            int length = buffer.getInt(offset + 4);
            require(length >= 0 && (long) offset + 8 + length <= bytes.length, "WAV chunk bounds");
            String tag = new String(bytes, offset, 4, StandardCharsets.US_ASCII);
            if ("fmt ".equals(tag)) {
                require(length >= 16, "PCM format chunk");
                valid = buffer.getShort(offset + 8) == 1 && buffer.getShort(offset + 10) == 1
                    && buffer.getInt(offset + 12) == 16_000 && buffer.getShort(offset + 22) == 16;
            } else if ("data".equals(tag)) {
                require(valid && length % 2 == 0, "16 kHz mono PCM16");
                short[] pcm = new short[length / 2];
                for (int i = 0; i < pcm.length; i++) pcm[i] = buffer.getShort(offset + 8 + i * 2);
                return pcm;
            }
            offset += 8 + length + (length & 1);
        }
        throw new AssertionError("No PCM data");
    }

    private interface SuspendedCall { Object invoke(Continuation<Object> continuation) throws Exception; }
    private static <T> T await(Class<T> expected, SuspendedCall call) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        Object[] outcome = new Object[1];
        Continuation<Object> continuation = new Continuation<Object>() {
            @Override public CoroutineContext getContext() { return EmptyCoroutineContext.INSTANCE; }
            @Override public void resumeWith(Object result) { outcome[0] = result; done.countDown(); }
        };
        Object immediate = call.invoke(continuation);
        if (immediate == null || expected.isInstance(immediate)) return expected.cast(immediate);
        require(done.await(180, TimeUnit.SECONDS), "Suspending call timed out");
        if (outcome[0] instanceof Result.Failure) throw new AssertionError("Suspending call failed", ((Result.Failure) outcome[0]).exception);
        return expected.cast(outcome[0]);
    }

    private interface Check { void run() throws Exception; }
    private void check(String name, Check action) {
        boolean passed = true;
        try { action.run(); } catch (Throwable problem) {
            passed = false;
            failures++;
            Log.e("CleanupReleaseSmoke", "Failed: " + name, problem);
        }
        tests++;
        Bundle status = new Bundle();
        status.putString("stream", "\n" + name + ": " + (passed ? "passed" : "failed") + "\n");
        sendStatus(0, status);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
