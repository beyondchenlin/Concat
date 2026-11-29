// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.profile;
import java.io.IOException;

/** One external document write per durable publication intent. Recovery is read-only. */
public final class ProfilePublication {
    private ProfilePublication() {}
    public static final class Failure extends IOException {
        public final String code;
        public Failure(String code){super(code);this.code=code;}
    }
    public interface Document {
        void validateLocal(ProfileLedger.Job job) throws IOException;
        ProfileArchive.Digest read(ProfileLedger.Job job) throws IOException;
        void write(ProfileLedger.Job job) throws IOException;
    }
    public static void publish(ProfileLedger.Store store,Document document) throws IOException {
        ProfileLedger.State state=store.read();ProfileLedger.Job job=state.pending;
        if(job==null||job.phase!=ProfileLedger.Phase.BACKUP_READY)throw new Failure("InvalidControlRecord");
        document.validateLocal(job);
        if(document.read(job).bytes!=0)throw new Failure("BackupDestinationChanged");
        ProfileLedger.Job publishing=job.publishing();
        store.write(state.job(publishing)); // Before the first destructive provider open.
        document.write(publishing);
        recover(store,document);
    }
    public static void recover(ProfileLedger.Store store,Document document)throws IOException {
        ProfileLedger.Job job=store.read().pending;
        if(job==null||job.phase!=ProfileLedger.Phase.PUBLISHING)throw new Failure("InvalidControlRecord");
        ProfileArchive.Digest readback=document.read(job);
        if(readback.bytes!=job.expectedBytes||!readback.sha256.equals(job.snapshotReceipt))
            throw new Failure("BackupDestinationChanged");
        ProfileLedger.completeBackup(store);
    }
}
