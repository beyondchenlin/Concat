// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.profile;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.Objects;

/**
 * The durable selection and its unfinished job are ONE atomic record.
 * No database, engine, filesystem deletion, or credential access lives here.
 * Every mutating caller must own the application's transfer control lock.
 */
public final class ProfileLedger {
    private ProfileLedger() {}
    public enum Kind { BACKUP, IMPORT, ACTIVATE, ROLLBACK }
    public enum Phase { QUEUED, REVIEW, APPLYING, CANCELLING, BACKUP_READY, PUBLISHING }

    public static final class Selection {
        public final String id, namespace, receipt, language;
        public Selection(String id, String namespace, String receipt, String language) {
            if (!id.equals("base") && !id.matches("[a-f0-9]{32}")) throw invalid();
            if (id.equals("base")) {
                if (!namespace.isEmpty() || !receipt.isEmpty()) throw invalid();
            } else if (!namespace.matches("[a-f0-9]{32}") || !receipt.matches("[a-f0-9]{64}")) {
                throw invalid();
            }
            if (language == null || !language.matches("[A-Za-z]{2,3}(-[A-Za-z]{2,4})?")) throw invalid();
            this.id=id; this.namespace=namespace; this.receipt=receipt; this.language=language;
        }
        public Selection language(String value) { return new Selection(id,namespace,receipt,value); }
        public boolean sameProfile(Selection other) {
            return other != null && id.equals(other.id) && namespace.equals(other.namespace)
                && receipt.equals(other.receipt);
        }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Selection)) return false;
            Selection p=(Selection)o;
            return sameProfile(p) && language.equals(p.language);
        }
        @Override public int hashCode() { return Objects.hash(id,namespace,receipt,language); }
    }

    public static final class Job {
        public final String id, namespace, uri, staged, snapshotReceipt;
        public final Kind kind;
        public final Phase phase;
        public final Selection source, previous, target;
        public final boolean includeModels, includeHistory, ownedReadGrant, ownedWriteGrant;
        public final int attempt;
        public final long expectedBytes;

        public Job(String id, String namespace, Kind kind, Phase phase, Selection source,
                   Selection previous, Selection target, String uri, boolean includeModels,
                   boolean includeHistory, boolean ownedReadGrant, boolean ownedWriteGrant,
                   int attempt, String staged, String snapshotReceipt) {
            this(id,namespace,kind,phase,source,previous,target,uri,includeModels,includeHistory,
                ownedReadGrant,ownedWriteGrant,attempt,staged,snapshotReceipt,0);
        }
        public Job(String id, String namespace, Kind kind, Phase phase, Selection source,
                   Selection previous, Selection target, String uri, boolean includeModels,
                   boolean includeHistory, boolean ownedReadGrant, boolean ownedWriteGrant,
                   int attempt, String staged, String snapshotReceipt,long expectedBytes) {
            if (id==null || !id.matches("[a-f0-9]{32}") || namespace==null
                || !namespace.matches("[a-f0-9]{32}") || kind==null || phase==null
                || source==null || attempt<0 || attempt>10000 || uri==null || uri.length()>16384
                || staged==null || snapshotReceipt==null) throw invalid();
            if (!staged.isEmpty() && !(kind==Kind.IMPORT && staged.matches("incoming-[0-9]{1,5}"))
                && !(kind==Kind.BACKUP && staged.matches("archive-[a-f0-9]{32}\\.zip"))) throw invalid();
            if (expectedBytes<0 || expectedBytes>8L*1024*1024*1024) throw invalid();
            if ((phase==Phase.BACKUP_READY || phase==Phase.PUBLISHING)
                && (kind!=Kind.BACKUP || staged.isEmpty() || snapshotReceipt.isEmpty() || expectedBytes==0)) throw invalid();
            if (!snapshotReceipt.isEmpty() && !snapshotReceipt.matches("[a-f0-9]{64}")) throw invalid();
            if ((kind==Kind.IMPORT || kind==Kind.BACKUP) && !uri.startsWith("content://")) throw invalid();
            if ((kind==Kind.ACTIVATE || kind==Kind.ROLLBACK) && (target==null || !uri.isEmpty())) throw invalid();
            if ((phase==Phase.APPLYING || phase==Phase.REVIEW) && (target==null || kind==Kind.BACKUP)) throw invalid();
            if (kind==Kind.IMPORT && target!=null
                && (!target.id.equals(id) || !target.namespace.equals(namespace))) throw invalid();
            this.id=id;this.namespace=namespace;this.kind=kind;this.phase=phase;
            this.source=source;this.previous=previous;this.target=target;this.uri=uri;
            this.includeModels=includeModels;this.includeHistory=includeHistory;
            this.ownedReadGrant=ownedReadGrant;this.ownedWriteGrant=ownedWriteGrant;
            this.attempt=attempt;this.staged=staged;this.snapshotReceipt=snapshotReceipt;this.expectedBytes=expectedBytes;
        }
        private Job copy(Phase phase, Selection source, Selection target, int attempt,
                         String staged, String receipt) {
            return new Job(id,namespace,kind,phase,source,previous,target,uri,includeModels,
                includeHistory,ownedReadGrant,ownedWriteGrant,attempt,staged,receipt,expectedBytes);
        }
        public Job archiveReady(String name,String digest,long bytes) {
            if(kind!=Kind.BACKUP || phase!=Phase.QUEUED)throw invalid();
            return new Job(id,namespace,kind,Phase.BACKUP_READY,source,previous,target,uri,includeModels,
                includeHistory,ownedReadGrant,ownedWriteGrant,attempt,name,digest,bytes);
        }
        public Job publishing() {
            if(kind!=Kind.BACKUP || phase!=Phase.BACKUP_READY)throw invalid();
            return copy(Phase.PUBLISHING,source,target,attempt,staged,snapshotReceipt);
        }
        public Job newBackupDestination(String uri,boolean ownedRead,boolean ownedWrite) {
            if(kind!=Kind.BACKUP || !(phase==Phase.QUEUED || phase==Phase.BACKUP_READY || phase==Phase.PUBLISHING))throw invalid();
            return new Job(id,namespace,kind,phase==Phase.QUEUED?Phase.QUEUED:Phase.BACKUP_READY,
                source,previous,target,uri,includeModels,includeHistory,ownedRead,ownedWrite,attempt,staged,snapshotReceipt,expectedBytes);
        }
        public Job inputAttempt() {
            if (phase!=Phase.QUEUED || kind!=Kind.IMPORT || !snapshotReceipt.isEmpty()) throw invalid();
            return copy(phase,source,target,attempt+1,"incoming-"+(attempt+1),"");
        }
        public Job inputReady(String digest) {
            if (phase!=Phase.QUEUED || kind!=Kind.IMPORT || staged.isEmpty()) throw invalid();
            return copy(phase,source,target,attempt,staged,digest);
        }
        public Job reviewed(Selection imported) {
            if (phase!=Phase.QUEUED || kind!=Kind.IMPORT || snapshotReceipt.isEmpty()) throw invalid();
            return copy(Phase.REVIEW,source,imported,attempt,staged,snapshotReceipt);
        }
        private Job applying(Selection latestSource) {
            if (kind==Kind.BACKUP || target==null || !(phase==Phase.QUEUED || phase==Phase.REVIEW)) throw invalid();
            return copy(Phase.APPLYING,latestSource,target,attempt,staged,snapshotReceipt);
        }
        private Job cancelling() { return copy(Phase.CANCELLING,source,target,attempt,staged,snapshotReceipt); }
    }

    public static final class State {
        public final Selection active, previous;
        public final Job pending;
        public final String lastJob, lastResult;
        public State(Selection active, Selection previous, Job pending, String lastJob, String lastResult) {
            if (active==null || lastJob==null || lastResult==null
                || (!lastJob.isEmpty() && !lastJob.matches("[a-f0-9]{32}"))
                || !lastResult.matches("[A-Z_]{0,48}")) throw invalid();
            if (pending!=null && (!pending.source.sameProfile(active)
                || !Objects.equals(pending.previous,previous))) throw invalid();
            this.active=active;this.previous=previous;this.pending=pending;
            this.lastJob=lastJob;this.lastResult=lastResult;
        }
        public static State initial(String language) {
            return new State(new Selection("base","","",language),null,null,"","");
        }
        public State job(Job job) { return new State(active,previous,job,lastJob,lastResult); }
    }
    public interface Store {
        State read() throws IOException;
        /** Returns only once the atomic record and its parent directory are durable. */
        void write(State state) throws IOException;
    }
    public interface Languages {
        String read() throws IOException;
        /** Must synchronously persist or throw; no asynchronous preference apply. */
        void write(String language) throws IOException;
    }
    public interface Validator { void check(Selection selection) throws IOException; }

    /** Explicit, bounded format; never Java object serialization. */
    public static byte[] encode(State state) throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try (DataOutputStream out=new DataOutputStream(bytes)) {
            out.writeInt(0x424B5054); out.writeInt(1);
            writeSelection(out,state.active); writeSelection(out,state.previous);
            out.writeUTF(state.lastJob);out.writeUTF(state.lastResult);
            Job j=state.pending;out.writeBoolean(j!=null);
            if (j!=null) {
                out.writeUTF(j.id);out.writeUTF(j.namespace);out.writeUTF(j.kind.name());out.writeUTF(j.phase.name());
                writeSelection(out,j.source);writeSelection(out,j.previous);writeSelection(out,j.target);
                out.writeUTF(j.uri);out.writeBoolean(j.includeModels);out.writeBoolean(j.includeHistory);
                out.writeBoolean(j.ownedReadGrant);out.writeBoolean(j.ownedWriteGrant);
                out.writeInt(j.attempt);out.writeUTF(j.staged);out.writeUTF(j.snapshotReceipt);out.writeLong(j.expectedBytes);
            }
        }
        if (bytes.size()>131072) throw new IOException("Profile control record too large");
        return bytes.toByteArray();
    }
    public static State decode(byte[] bytes) throws IOException {
        if (bytes.length>131072) throw new IOException("Profile control record too large");
        try (DataInputStream in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt()!=0x424B5054 || in.readInt()!=1) throw new IOException("Unsupported profile control version");
            Selection active=readSelection(in), previous=readSelection(in);
            String lastJob=in.readUTF(),lastResult=in.readUTF(); Job j=null;
            if (in.readBoolean()) {
                j=new Job(in.readUTF(),in.readUTF(),Kind.valueOf(in.readUTF()),Phase.valueOf(in.readUTF()),
                    readSelection(in),readSelection(in),readSelection(in),in.readUTF(),
                    in.readBoolean(),in.readBoolean(),in.readBoolean(),in.readBoolean(),
                    in.readInt(),in.readUTF(),in.readUTF(),in.readLong());
            }
            if (in.read()!=-1) throw new IOException("Trailing profile control data");
            return new State(active,previous,j,lastJob,lastResult);
        } catch (IllegalArgumentException e) { throw new IOException("Invalid profile control record"); }
    }
    private static void writeSelection(DataOutputStream out, Selection p) throws IOException {
        out.writeBoolean(p!=null);
        if (p!=null) {out.writeUTF(p.id);out.writeUTF(p.namespace);out.writeUTF(p.receipt);out.writeUTF(p.language);}
    }
    private static Selection readSelection(DataInputStream in) throws IOException {
        return !in.readBoolean()?null:new Selection(in.readUTF(),in.readUTF(),in.readUTF(),in.readUTF());
    }

    public static void queue(Store store, Job job) throws IOException {
        State state=store.read();
        if (state.pending!=null || !job.source.sameProfile(state.active)
            || job.phase!=Phase.QUEUED || !Objects.equals(job.previous,state.previous)) throw invalid();
        store.write(state.job(job));
    }

    /** Review confirmation, or an explicitly queued activation/rollback. */
    public static void beginApply(Store store, Languages languages, Validator validator) throws IOException {
        State state=store.read(); Job job=requirePending(state);
        if (job.kind==Kind.IMPORT && job.phase!=Phase.REVIEW) throw invalid();
        validator.check(job.target);
        Job next=job.applying(state.active.language(languages.read()));
        // Old selection, old previous selection AND old language precede either write below.
        store.write(new State(next.source,state.previous,next,state.lastJob,state.lastResult));
    }

    /** Idempotent after interruption at either durable write. */
    public static Selection finishApply(Store store, Languages languages, Validator validator) throws IOException {
        State state=store.read();Job job=requirePending(state);
        if (job.phase!=Phase.APPLYING) throw invalid();
        validator.check(job.target);
        languages.write(job.target.language);
        // This atomic record IS the pointer commit. No separate pointer file can disagree.
        store.write(new State(job.target,job.source,null,job.id,"SWITCHED"));
        return job.target;
    }

    public static void completeBackup(Store store) throws IOException {
        State state=store.read();Job job=requirePending(state);
        if (job.kind!=Kind.BACKUP || job.phase!=Phase.PUBLISHING) throw invalid();
        store.write(new State(state.active,state.previous,null,job.id,"BACKUP_VERIFIED"));
    }

    /** Never rolls a committed selection back implicitly, and never deletes a profile. */
    public static void cancel(Store store, Languages languages) throws IOException {
        State state=store.read(); Job job=state.pending;
        if (job==null) return;
        if (job.phase==Phase.APPLYING) {
            job=job.cancelling();
            store.write(state.job(job)); // A restart must continue cancellation, not activation.
        }
        if (job.phase==Phase.CANCELLING) languages.write(job.source.language);
        // QUEUED/REVIEW never changed the language; preserve later ordinary language edits.
        store.write(new State(job.source,state.previous,null,job.id,"CANCELLED_RETAINED"));
    }

    private static Job requirePending(State state) {
        if (state.pending==null) throw invalid(); return state.pending;
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid profile control state");
    }
}
