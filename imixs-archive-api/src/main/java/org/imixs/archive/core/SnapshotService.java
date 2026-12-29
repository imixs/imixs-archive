/*******************************************************************************
 * Imixs-Workflow Archive 
 * Copyright (C) 2001-2018 Imixs Software Solutions GmbH,  
 * http://www.imixs.com
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 * 
 *
 * Project: 
 * 	http://www.imixs.org
 *
 * Contributors:  
 * 	Imixs Software Solutions GmbH - initial API and implementation
 * 	Ralph Soika - Software Developer
 *******************************************************************************/

package org.imixs.archive.core;

import java.security.NoSuchAlgorithmException;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.TimeZone;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.imixs.archive.core.cassandra.ArchiveRemoteService;
import org.imixs.melman.RestAPIException;
import org.imixs.workflow.FileData;
import org.imixs.workflow.ItemCollection;
import org.imixs.workflow.WorkflowKernel;
import org.imixs.workflow.engine.DocumentEvent;
import org.imixs.workflow.engine.DocumentService;
import org.imixs.workflow.engine.EventLogService;
import org.imixs.workflow.exceptions.AccessDeniedException;

import jakarta.annotation.Resource;
import jakarta.annotation.security.DeclareRoles;
import jakarta.annotation.security.RunAs;
import jakarta.ejb.EJB;
import jakarta.ejb.LocalBean;
import jakarta.ejb.SessionContext;
import jakarta.ejb.Stateless;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

/**
 * This service component provides a mechanism to transfer the content of a
 * workitem into a snapshot workitem. Attached files will be linked from the
 * snapshot-workitem to the origin-workitem.
 * 
 * The snapshot process includes the following stages:
 * 
 * <ol>
 * <li>create a copy of the origin workitem instance
 * <li>compute a snapshot $uniqueId based on the origin workitem suffixed with a
 * timestamp
 * <li>change the type of the snapshot-workitem with the prefix 'snapshot-'
 * <li>If an old snapshot already exists, Files are compared to the current $
 * files and, if necessary, stored in the Snapshot applied
 * <li>remove the file content form the origin-workitem
 * <li>store the snapshot uniqeId into the origin-workitem as a reference
 * ($snapshotID)
 * <li>remove deprecated snapshots
 * </ol>
 * 
 * A snapshot workitem holds a reference to the origin workitem by its own
 * $uniqueId which is always the $uniqueId from the origin workitem suffixed
 * with a timestamp.
 * <p>
 * 
 * <pre>
 * 7009e427-7078-4492-af78-0a1145a736df-[SNAPSHOT TIMESTAMP]
 * </pre>
 * <p>
 * During the snapshot creation the snapshot-uniquId is stored into the origin
 * workitem.
 * <p>
 * The SnapshotService implements the CDI Observer pattern provided from the
 * DocumentService.
 * <p>
 * Model entries are not part of the snapshot concept
 * <p>
 * Note: The SnapshotService replaces the BlobWorkitems mechanism which was
 * earlier part of the DMSPlugin from the imixs-marty project. The
 * SnapshotService provides a migration mechanism for old BlobWorkitems. The old
 * BlobWorkitems will not be deleted. If the DMSPlugin is still active and
 * documents from the type 'workitemlob' will be saved, the SnapshotService
 * throws a SnapshotException.
 * <p>
 * <strong>SnapshotService</strong><br />
 * Since version 2.0 a Imixs Archive Service can be connected to a
 * Imixs-Workflow instance. If the environment variable
 * 'ARCHIVE_SERVICE_ENDPONT' is set, than the snapshot service creates a
 * EventLog entry each time a snapshot was generated. The Archive SyncService
 * scans for the EventLog entries in an asynchronous way and pulls the snaphots
 * directly into the Archive (Cassandra).
 * <p>
 * <strong>BackupService</strong><br />
 * Since version 2.4 an optional BackupService can be connected to a
 * Imixs-Workflow instance. If the environment variable 'BACKUP_SERVICE_ENDPONT'
 * is set, than the snapshot service creates a EventLog entry each time a
 * snapshot was generated. The BackupService scans for these EventLog entries in
 * an asynchronous way and stores the snaphots into a backup space
 * <p>
 * <strong>Protecting existing file content</strong><br />
 * If a file is uploaded with the same name as an already existing file, but
 * with different content, the SnapshotService does not discard the old content
 * by default. Instead, the old version is kept as an additional FileData
 * object. Its name is extended with a UTC timestamp, placed in front of the
 * file extension:
 * 
 * <pre>
 * invoice.pdf  =>  invoice-[2024-03-15T09:30:00.000Z].pdf   (old content)
 *                  invoice.pdf                              (new content)
 * </pre>
 * <p>
 * Whether content has changed is detected by comparing the MD5 checksums.
 * Saving identical content again does not create an additional version.
 * <p>
 * There are two ways to disable this protection, so that the old content is
 * replaced without keeping a copy:
 * <ul>
 * <li><strong>Globally for all files:</strong> set the config property
 * <code>snapshot.overwriteFileContent=true</code>. The default value is
 * <code>false</code> (existing content is protected).
 * <li><strong>For individual files of one workitem:</strong> add the file names
 * to the item <code>$snapshot.overwriteFileContent</code> of the origin
 * workitem before it is saved. The names must match exactly:
 * 
 * <pre>
 * workitem.replaceItemValue("$snapshot.overwriteFileContent", Arrays.asList("invoice.pdf", "report.docx"));
 * </pre>
 * 
 * This item is not a permanent setting. It is cleared as soon as it has been
 * evaluated against a previous snapshot, and must be set again for each save
 * operation that should overwrite content.
 * </ul>
 * <p>
 * Note: The property and the item have similar names, but different types. The
 * property <code>snapshot.overwriteFileContent</code> is a boolean, the item
 * <code>$snapshot.overwriteFileContent</code> (with a leading '$') is a list of
 * file names.
 * 
 * @version 2.0
 * @author rsoika
 */
@Stateless
@LocalBean
@DeclareRoles({ "org.imixs.ACCESSLEVEL.MANAGERACCESS" })
@RunAs("org.imixs.ACCESSLEVEL.MANAGERACCESS")
public class SnapshotService {

    public static final String REGEX_URL_PATTERN = "^(http|https|ftp|file)://[-a-zA-Z0-9+&@#/%?=~_|!:,.;]*[-a-zA-Z0-9+&@#/%=~_|]";

    public static final String SNAPSHOTID = "$snapshotid";

    public static final String TYPE_PRAFIX = "snapshot-";
    public static final String NOSNAPSHOT = "$nosnapshot"; // ignore snapshots
    public static final String SKIPSNAPSHOT = "$skipsnapshot"; // skip snapshot creation

    public final static String ITEM_FILEDATA_FILE_NAMES = "$file.names"; // list of files
    public final static String ITEM_FILEDATA_FILE_COUNT = "$file.count"; // count of files
    /**
     * Item of the origin workitem with a list of file names to be overwritten
     * without keeping the old content. The item is cleared after it has been
     * evaluated.
     */
    public final static String ITEM_SNAPSHOT_OVERWRITEFILECONTENT = "$snapshot.overwriteFileContent";
    public static final String ITEM_BACKUPRESTORE = "$backuprestore";

    public static final String PROPERTY_SNAPSHOT_WORKITEMLOB_SUPPORT = "snapshot.workitemlob_suport";
    public static final String PROPERTY_SNAPSHOT_HISTORY = "snapshot.history";
    /**
     * Boolean config property. 'true' disables the protection of existing file
     * content for all files. The default value is 'false'.
     */
    public static final String PROPERTY_SNAPSHOT_OVERWRITEFILECONTENT = "snapshot.overwriteFileContent";

    // rest service endpoint
    public static final String ENV_ARCHIVE_SERVICE_ENDPOINT = "archive.service.endpoint";
    public static final String ENV_ARCHIVE_SERVICE_INTERVAL = "archive.service.interval";
    public static final String ENV_ARCHIVE_SERVICE_DEADLOCK = "archive.service.deadlock";
    public static final String ENV_ARCHIVE_SERVICE_USER = "archive.service.user";
    public static final String ENV_ARCHIVE_SERVICE_PASSWORD = "archive.service.password";
    public static final String ENV_ARCHIVE_SERVICE_AUTHMETHOD = "archive.service.authmethod";
    public static final String ENV_BACKUP_SERVICE_ENDPOINT = "backup.service.endpoint";

    // OIDC
    public static final String ENV_OIDC_AUTH_ENDPOINT = "oidc.auth.endpoint";
    public static final String ENV_OIDC_AUTH_CLIENT_ID = "oidc.auth.client.id";
    public static final String ENV_OIDC_AUTH_CLIENT_SECRET = "oidc.auth.client.secret";

    public static final String EVENTLOG_TOPIC_ADD = "snapshot.add";
    public static final String EVENTLOG_TOPIC_REMOVE = "snapshot.remove";
    public static final String EVENTLOG_TOPIC_BACKUP = "snapshot.backup";

    public final static String ITEM_MD5_CHECKSUM = "md5checksum";

    @Resource
    SessionContext ejbCtx;

    @EJB
    DocumentService documentService;

    @EJB
    ArchiveRemoteService archiveRemoteService;

    @EJB
    EventLogService eventLogService;

    @Inject
    @ConfigProperty(name = PROPERTY_SNAPSHOT_WORKITEMLOB_SUPPORT, defaultValue = "false")
    boolean allowWorkitemLob;

    @Inject
    @ConfigProperty(name = PROPERTY_SNAPSHOT_OVERWRITEFILECONTENT, defaultValue = "false")
    boolean overwriteFileContent;

    @Inject
    @ConfigProperty(name = PROPERTY_SNAPSHOT_HISTORY, defaultValue = "1")
    int iSnapshotHistory;

    @Inject
    @ConfigProperty(name = ENV_ARCHIVE_SERVICE_ENDPOINT)
    Optional<String> archiveServiceEndpoint;

    @Inject
    @ConfigProperty(name = ENV_BACKUP_SERVICE_ENDPOINT)
    Optional<String> backupServiceEndpoint;

    private static Logger logger = Logger.getLogger(SnapshotService.class.getName());

    /**
     * The snapshot-workitem is created immediately after the workitem was processed
     * and before the workitem is saved.
     */
    public void onSave(@Observes DocumentEvent documentEvent) {
        boolean debug = logger.isLoggable(Level.FINE);

        String type = documentEvent.getDocument().getType();

        if (documentEvent.getEventType() != DocumentEvent.ON_DOCUMENT_SAVE) {
            // skip
            return;
        }
        if (type.startsWith(TYPE_PRAFIX)) {
            // skip recursive call
            return;
        }

        if ("model".equals(type)) {
            // skip models
            return;
        }

        if (documentEvent.getDocument().getItemValueBoolean(NOSNAPSHOT)) {
            // skip if NOSNAPSHOT is true
            return;
        }

        if (documentEvent.getDocument().getItemValueBoolean(SKIPSNAPSHOT)) {
            // skip snaphsot creation and clear flag immediately.
            documentEvent.getDocument().removeItem(SKIPSNAPSHOT);
            return;
        }

        // throw SnapshotException if a deprecated workitemlob is saved....
        if ("workitemlob".equals(type)) {
            // in case of snapshot.workitemlob_suport=true
            // we allow saving those workitems. This is need in migration mode only
            // Boolean allowWorkitemLob = Boolean.parseBoolean(
            // propertyService.getProperties().getProperty(PROPERTY_SNAPSHOT_WORKITEMLOB_SUPPORT,
            // "false"));
            if (allowWorkitemLob == true) {
                // needed only for migration
                // issue #16
                return;
            }
            // otherwise we throw a exception !
            throw new SnapshotException(SnapshotException.INVALID_DATA,
                    "deprecated workitemlob - SnapshotService can not be combined with deprecated version of marty (3.1).");
        }

        // 0.) update the dms information
        try {
            updateCustomAttributes(documentEvent.getDocument(), ejbCtx.getCallerPrincipal().getName());
        } catch (NoSuchAlgorithmException | IllegalStateException e) {
            throw new SnapshotException(SnapshotException.INVALID_DATA,
                    "Update DMS Meta Data failed: " + e.getMessage(), e);
        }

        // 1.) create a copy of the current workitem
        if (debug) {
            logger.fine("creating new snapshot-workitem.... ");
        }
        ItemCollection snapshot = (ItemCollection) documentEvent.getDocument().clone();

        // 2.) compute a snapshot $uniqueId containing a timestamp
        String snapshotUniqueID = documentEvent.getDocument().getUniqueID() + "-" + System.currentTimeMillis();
        if (debug) {
            logger.fine("snapshot-uniqueid=" + snapshotUniqueID);
        }
        snapshot.replaceItemValue(WorkflowKernel.UNIQUEID, snapshotUniqueID);

        // 3. change the type with the prefix 'snapshot-'
        type = TYPE_PRAFIX + documentEvent.getDocument().getType();
        if (debug) {
            logger.fine("new document type = " + type);
        }
        snapshot.replaceItemValue(WorkflowKernel.TYPE, type);

        // 4. If an old snapshot already exists, File content is taken from the last
        // snapshot.
        // It is important here, that we fetch the last snapshot by the property
        // "snapshotID". This is because in case that in one transaction multiple saves
        // are performed on the same workitem, a SQL query in JPA does not work and
        // returns an empty result as long as the transaction is not closed. But the
        // method docmentService.load() does fetch a newly saved document by its primary
        // key within the same transaction.
        ItemCollection lastSnapshot = documentService.load(documentEvent.getDocument().getItemValueString(SNAPSHOTID));
        boolean isBlobWorkitem = false; // support deprecated $blobWorkitems...

        // in case that we have no snapshot but a UNIQUEIDSOURCE we can lookup here the
        // snapshot from the origin version
        if (lastSnapshot == null
                && !documentEvent.getDocument().getItemValueString(WorkflowKernel.UNIQUEIDSOURCE).isEmpty()) {

            if (debug) {
                logger.fine("lookup last snapshot from origin version: '"
                        + documentEvent.getDocument().getItemValueString(WorkflowKernel.UNIQUEIDSOURCE) + "'");
            }
            lastSnapshot = documentService.load(documentEvent.getDocument().getItemValueString(SNAPSHOTID));
        }

        // in case that we have still no snapshot but a $blobWorkitem we can lookup
        // here the deprecated $blobWorkitem
        if (lastSnapshot == null && !documentEvent.getDocument().getItemValueString("$blobworkitem").isEmpty()) {
            if (debug) {
                logger.fine("lookup last blobworkitem: '"
                        + documentEvent.getDocument().getItemValueString("$blobworkitem") + "'");
            }
            // try to load the blobWorkitem
            lastSnapshot = documentService.load(documentEvent.getDocument().getItemValueString("$blobworkitem"));
            if (lastSnapshot != null) {
                logger.info("migrating file content from deprecated blobWorkitem '"
                        + documentEvent.getDocument().getUniqueID() + "' ....");
                isBlobWorkitem = true; // support deprecated $blobWorkitems...
            }
        }

        if (lastSnapshot != null) {
            // take over missing file content from the last found snapshot and protect old
            // content of files which have been replaced by a new version
            copyFilesFromItemCollection(lastSnapshot, snapshot, documentEvent.getDocument(), overwriteFileContent,
                    isBlobWorkitem);
        }

        // 5. remove file data object
        List<FileData> files = documentEvent.getDocument().getFileData();
        // empty data...
        byte[] empty = {};
        for (FileData fileData : files) {
            if (fileData.getContent() != null && fileData.getContent().length > 0) {
                // update the file name with empty data
                if (debug) {
                    logger.fine("drop content for file '" + fileData.getName() + "'");
                }
                FileData _fileData = new FileData(fileData.getName(), empty, fileData.getContentType(),
                        fileData.getAttributes());
                documentEvent.getDocument().addFileData(_fileData);
            }
        }

        // 6. store the snapshot uniqeId into the origin-workitem ($snapshotID)
        documentEvent.getDocument().replaceItemValue(SNAPSHOTID, snapshot.getUniqueID());

        // 7. save the snapshot immutable and without indexing....
        snapshot.replaceItemValue(DocumentService.NOINDEX, true);
        snapshot.replaceItemValue(DocumentService.IMMUTABLE, true);

        documentService.save(snapshot);

        // 8. remove deprecated snapshots
        cleanSnaphostHistory(snapshot.getUniqueID());

        // 9. write archive event log entry only if we have a ArchiveService...
        if (archiveServiceEndpoint.isPresent() && !archiveServiceEndpoint.get().isEmpty()) {
            if (debug) {
                logger.finest("......create event log entry " + EVENTLOG_TOPIC_ADD);
            }
            eventLogService.createEvent(EVENTLOG_TOPIC_ADD, snapshot.getUniqueID());
        } else {
            // 10. write backup event log entry...
            // If no ArchiveService is connected, but a BackupService, than we create
            // immediately a Backup Event
            if (backupServiceEndpoint.isPresent() && !backupServiceEndpoint.get().isEmpty()) {
                if (debug) {
                    logger.finest("......create event log entry " + EVENTLOG_TOPIC_BACKUP);
                }
                eventLogService.createEvent(EVENTLOG_TOPIC_BACKUP, snapshot.getUniqueID());
            }
        }
    }

    /**
     * All existing snapshot-workitems will be deleted when the workitem is removed.
     */
    public void onDelete(@Observes DocumentEvent documentEvent) {

        String type = documentEvent.getDocument().getType();

        if (documentEvent.getEventType() != DocumentEvent.ON_DOCUMENT_DELETE) {
            // skip
            return;
        }
        if (type.startsWith(TYPE_PRAFIX)) {
            // skip recursive call
            return;
        }

        // verify and delete deprecated $blobwWrkitem
        if (!documentEvent.getDocument().getItemValueString("$blobworkitem").isEmpty()) {
            // try to delete the blobWorkitem
            ItemCollection lobWorkitem = documentService
                    .load(documentEvent.getDocument().getItemValueString("$blobworkitem"));
            if (lobWorkitem != null) {
                logger.info("delete deprecated blobworkitem: '"
                        + documentEvent.getDocument().getItemValueString("$blobworkitem") + "'");
                documentService.remove(lobWorkitem);
            }
        }

        // 1.) find all snapshots
        List<ItemCollection> snappshotList = findAllSnapshots(documentEvent.getDocument().getUniqueID());

        // 2.) delete all snapshots
        for (ItemCollection snapshot : snappshotList) {
            documentService.remove(snapshot);
        }

    }

    /**
     * This method returns all existing Snapshot-workitems for a given $UNIQUEID.
     * 
     * The method queries the possible snapshot id-range for a given $UniqueId
     * sorted by creation date descending.
     * 
     * @param uniqueid
     * @return
     */
    public List<ItemCollection> findAllSnapshots(String uniqueid) {
        if (uniqueid == null || uniqueid.isEmpty()) {
            throw new SnapshotException(DocumentService.INVALID_UNIQUEID, "undefined $uniqueid");
        }
        String query = "SELECT document FROM Document AS document WHERE document.id > '" + uniqueid
                + "-' AND document.id < '" + uniqueid + "-9999999999999' ORDER BY document.id DESC";
        return documentService.getDocumentsByQuery(query, 999);
    }

    /**
     * This method loads the snapshot for a given origin workItem. The method first
     * tries to load the snapshot data directly form the documentService. If the
     * snapshot was already removed from the database the service calls the
     * Cassandra cluster to load the data.
     * 
     * @param workitem
     * @return ItemCollection - snapshot object if found
     */
    public ItemCollection findSnapshot(ItemCollection workitem) {
        String snapshotID;
        ItemCollection snapshot = null;
        // test if we have a $snapshotid
        snapshotID = workitem.getItemValueString("$snapshotid");
        if (!snapshotID.isEmpty()) {
            snapshot = documentService.load(snapshotID);
            if (snapshot == null) {
                // remote call...
                try {
                    List<ItemCollection> snapshotList = archiveRemoteService.loadSnapshotFromArchive(snapshotID);
                    if (snapshotList != null && snapshotList.size() > 0) {
                        snapshot = snapshotList.get(0);
                    }
                } catch (RestAPIException e) {
                    logger.warning("Failed to load remote snapshot data: " + e.getMessage());
                }
                return snapshot;
            }
        }
        return snapshot;
    }

    /**
     * This method returns the fileData from a snapshot by a given origin workItem
     * uniqueId.
     * 
     * @param uniqueId
     * @param file     - file name
     * @return FileData object for the given filename.
     */
    public FileData getWorkItemFile(String uniqueid, String file) {
        ItemCollection workItem;
        String snapshotID;

        // load workitem
        workItem = documentService.load(uniqueid);
        // test if we have a $snapshotid
        snapshotID = workItem.getItemValueString("$snapshotid");

        ItemCollection snapshot = documentService.load(snapshotID);
        if (snapshot != null) {
            return snapshot.getFileData(file);
        }

        return null;
    }

    /**
     * This method removes all snapshots older than defined by the imixs property
     * 'snapshot.hystory'. If the snapshot.history is set to '0' no
     * snapshot-workitems will be removed.
     * 
     * This method protects snapshots from a split-event which are assigned to the
     * current workitem but belong to the origin version!
     * 
     */
    void cleanSnaphostHistory(String snapshotID) {
        if (snapshotID == null || snapshotID.isEmpty()) {
            throw new SnapshotException(DocumentService.INVALID_UNIQUEID, "invalid " + SNAPSHOTID);
        }
        boolean debug = logger.isLoggable(Level.FINE);

        if (debug) {
            logger.fine(PROPERTY_SNAPSHOT_HISTORY + " = " + iSnapshotHistory);
        }
        // skip if history = 0
        if (iSnapshotHistory == 0) {
            return;
        }

        // we do not want to delete snapshots which belong to the origin workitem of a
        // spit event. With the following query thus snapshots will not be selected.
        if (debug) {
            logger.fine("cleanSnaphostHistory for $snapshotid: " + snapshotID);
        }
        String snapshtIDPfafix = snapshotID.substring(0, snapshotID.lastIndexOf('-'));
        String query = "SELECT document FROM Document AS document WHERE document.id > '" + snapshtIDPfafix
                + "-' AND document.id < '" + snapshotID + "' ORDER BY document.id ASC";

        List<ItemCollection> result = documentService.getDocumentsByQuery(query);
        while (result.size() >= iSnapshotHistory) {
            ItemCollection oldSnapshot = result.get(0);
            if (debug) {
                logger.fine("remove deprecated snapshot: " + oldSnapshot.getUniqueID());
            }
            try {

                // test if exists in current transaction
                // see issue #78
                if (documentService.load(oldSnapshot.getUniqueID()) != null) {
                    documentService.remove(oldSnapshot);
                } else {
                    if (debug) {
                        logger.fine("......snapshot '" + oldSnapshot.getUniqueID()
                                + "' can't be deleted in this transaction context.");
                    }
                }
            } catch (AccessDeniedException e) {
                logger.warning("remove deprecated snapshot '" + oldSnapshot.getUniqueID()
                        + "' failed, snapshot context='" + snapshotID + "' - failure: " + e.getMessage());
            }
            result.remove(0);
        }
    }

    /**
     * This helper method merges the file content of the last snapshot (source) into
     * the current snapshot (target). For each file of the target there are two
     * cases:
     * <p>
     * <strong>1. The file has no content</strong><br />
     * The file was not uploaded again. The content is copied from the source, while
     * the current file attributes are kept.
     * <p>
     * <strong>2. The file has content</strong><br />
     * The file is new or was uploaded again. If the source contains a file with the
     * same name but a different MD5 checksum, the old version is protected: it is
     * added under a new name with a timestamp suffix, e.g.
     * <p>
     * 'invoice.pdf' => 'invoice-[2024-03-15T09:30:00.000Z].pdf'
     * <p>
     * The target receives the protected version including its content. The origin
     * receives the same entry without content, because an origin workitem never
     * stores file content.
     * <p>
     * The old version is <strong>not</strong> protected, and is simply replaced by
     * the new content, if one of the following conditions is true:
     * <ul>
     * <li>the parameter 'overwriteFileContent' is 'true' (applies to all files)
     * <li>the file name is listed in the item '$snapshot.overwriteFileContent' of
     * the origin workitem (applies to the listed files only)
     * </ul>
     * The item '$snapshot.overwriteFileContent' is cleared at the end of this
     * method and therefore is only valid for one call.
     * 
     * @param source               - the last snapshot, providing the old file
     *                             content
     * @param target               - the current snapshot, will be updated
     * @param origin               - the origin workitem, will be updated
     * @param overwriteFileContent - true = never protect old content; false =
     *                             protect old content, except for the files listed
     *                             in the origin workitem
     * @param blobWorkitem         - true if the source is a deprecated blobWorkitem
     *                             (migration only)
     */
    private void copyFilesFromItemCollection(ItemCollection source, ItemCollection target, ItemCollection origin,
            boolean overwriteFileContent, boolean blobWorkitem) {

        boolean debug = logger.isLoggable(Level.FINE);

        List<FileData> files = target.getFileData();

        // optional list of file names to be overwritten without protecting the old
        // content
        List<String> overwriteFileList = origin.getItemValueList(ITEM_SNAPSHOT_OVERWRITEFILECONTENT, String.class);

        for (FileData fileData : files) {
            String fileName = fileData.getName();
            // Case 1: the file has no content, which means it was not uploaded again. In
            // this
            // case we copy the content from the last snapshot (source)
            byte[] content = fileData.getContent();
            if (content.length == 0 || (blobWorkitem && content.length <= 2)) { // <= 2 migration issue from
                                                                                // blob-workitem (size can be 1 byte)
                // fetch the old content from source...
                if (source != null) {
                    FileData oldFileData = source.getFileData(fileName);
                    if (oldFileData != null) {
                        if (debug) {
                            logger.fine("copy file content '" + fileName + "' from: " + source.getUniqueID());
                        }
                        // target.addFileData(new FileData(fileName, oldFileData.getContent(),
                        // oldFileData.getContentType(), oldFileData.getAttributes()));

                        // Here we copy the old content but the new attributes which maybe have changed
                        // (e.g. new ocr text)
                        target.addFileData(new FileData(fileName, oldFileData.getContent(),
                                fileData.getContentType(), fileData.getAttributes()));

                    } else {
                        // if the file data is a link/url we did not find content
                        if (fileName.matches(REGEX_URL_PATTERN)) {
                            // In case of an URL we do not need to copy the file content
                            if (debug) {
                                logger.fine("URL - no file content for " + fileName);
                            }
                        } else {
                            logger.warning("Missing file content!");
                        }
                    }
                } else {
                    logger.warning("Missing file content!");
                }
            } else {
                /*
                 * Case 2: the file has content, which means it is new or was uploaded again.
                 * 
                 * We protect the old content of a file with the same name, unless overwriting
                 * is allowed either globally (overwriteFileContent=true) or for this file name
                 * (listed in $snapshot.overwriteFileContent). If overwriting is allowed there
                 * is nothing to do, because the target already contains the new content.
                 */
                if (!overwriteFileContent && !(overwriteFileList.contains(fileName))) {
                    FileData oldFileData = source.getFileData(fileName);

                    // if the last snapshot does not contain this file, it is a new file and there
                    // is
                    // nothing to protect
                    if (oldFileData != null) {
                        // The last snapshot contains a file with the same name. The old version only
                        // needs to be protected if the content has really changed.
                        ItemCollection dmsColOrigin = new ItemCollection(fileData.getAttributes());
                        ItemCollection dmsColOld = new ItemCollection(oldFileData.getAttributes());
                        // compare MD5 checksums (computed by the method updateCustomAttributes)
                        if ((dmsColOrigin != null && dmsColOld != null)
                                && (!dmsColOrigin.getItemValueString(ITEM_MD5_CHECKSUM)
                                        .equals(dmsColOld.getItemValueString(ITEM_MD5_CHECKSUM)))) {

                            // The timestamp suffix is the date of the old version: $modified if
                            // available, otherwise $created.
                            // Note: both items are set by the method updateCustomAttributes()
                            Date fileDate = dmsColOld.getItemValueDate("$modified");
                            if (fileDate == null) {
                                fileDate = dmsColOld.getItemValueDate("$created");
                            }
                            if (fileDate == null) {
                                // should not happen that the $created does not exist (just for backward
                                // compatibility)
                                fileDate = new Date();
                            }
                            TimeZone tz = TimeZone.getTimeZone("UTC");
                            // quoted "Z" to indicate UTC, no timezone offset
                            DateFormat df = new SimpleDateFormat("[yyyy-MM-dd'T'HH:mm:ss.SSS'Z']");
                            df.setTimeZone(tz);
                            // construct the new file name, the timestamp is placed in front of the file
                            // extension, e.g. 'invoice-[2024-03-15T09:30:00.000Z].pdf'
                            String sTimeStamp = df.format(fileDate);
                            String protectedFileName = null;
                            int iFileDot = fileName.lastIndexOf('.');
                            if (iFileDot > 0) {
                                protectedFileName = fileName.substring(0, iFileDot) + "-" + sTimeStamp
                                        + fileName.substring(iFileDot);
                            } else {
                                protectedFileName = fileName + "-" + sTimeStamp;
                            }

                            // add the old version with its content to the snapshot (target), and with
                            // empty content to the origin workitem
                            byte[] empty = {};
                            dmsColOld.replaceItemValue("txtname", protectedFileName);
                            target.addFileData(new FileData(protectedFileName, oldFileData.getContent(),
                                    oldFileData.getContentType(), dmsColOld.getAllItems()));
                            origin.addFileData(new FileData(protectedFileName, empty, oldFileData.getContentType(),
                                    dmsColOld.getAllItems()));
                        }
                    }
                }
            }
        }

        // Clear the list of files to be overwritten. It is only valid for one save
        // operation, so that the next upload of the same file is protected again.
        origin.replaceItemValue(ITEM_SNAPSHOT_OVERWRITEFILECONTENT, "");

    }

    /**
     * This method updates the property customAttributes for each file of the
     * current workitem with the meta data of attached files or links.
     * <p>
     * In addition the method generates the items 'dms_count' and 'dms_names' with
     * the number of attachments and a list of all filenames.
     * 
     * @param workitem - target workitem
     * @param username - optional username
     * @throws NoSuchAlgorithmException
     * 
     */
    private void updateCustomAttributes(ItemCollection workitem, String username) throws NoSuchAlgorithmException {

        List<FileData> currentFileData = workitem.getFileData();
        // String customContent = "";
        // now we test for each file entry if a new content was uploaded....
        for (FileData fileData : currentFileData) {

            ItemCollection customAtributes = new ItemCollection(fileData.getAttributes());

            // if we have a content than we compute the MD5 checksum and the size of the
            // file
            if (fileData.getContent() != null && fileData.getContent().length > 1) {
                String oldChecksum = customAtributes.getItemValueString(ITEM_MD5_CHECKSUM);

                String newChecksum = fileData.generateMD5();
                customAtributes.replaceItemValue(ITEM_MD5_CHECKSUM, newChecksum);
                customAtributes.replaceItemValue("size", fileData.getContent().length);
                customAtributes.replaceItemValue("txtname", fileData.getName());

                // take the item §lastEventDate to mark the timestamp of creation or modified.
                Date eventDate = workitem.getItemValueDate(WorkflowKernel.LASTEVENTDATE);
                if (eventDate == null) {
                    // fall back if no $lastEventDate exists (for non-workflow documents)
                    eventDate = new Date();
                }
                // verify if newChecksum has changed...
                if (!oldChecksum.isEmpty() && !oldChecksum.equals(newChecksum)) {
                    // add modification data
                    customAtributes.replaceItemValue("$modified", eventDate);
                    customAtributes.replaceItemValue("$editor", username);
                } else {

                    customAtributes.replaceItemValue("$created", eventDate);
                    customAtributes.replaceItemValue("$creator", username);
                    customAtributes.replaceItemValue("namcreator", username);
                }
                // update custom attributes....
                fileData.setAttributes(customAtributes.getAllItems());
                workitem.addFileData(fileData);

            }
        }

    }

}