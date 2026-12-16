package org.eclipse.epsilon.lsp;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams;
import org.eclipse.lsp4j.FileChangeType;
import org.eclipse.lsp4j.FileEvent;
import org.eclipse.lsp4j.services.WorkspaceService;

public class EpsilonWorkspaceService implements WorkspaceService {

    protected EpsilonLanguageServer languageServer;

    public EpsilonWorkspaceService(EpsilonLanguageServer languageServer) {
        this.languageServer = languageServer;
    }
    
    @Override
    public void didChangeWorkspaceFolders(DidChangeWorkspaceFoldersParams params) {
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
    }

    @Override
    public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
        List<URI> changedFiles = new ArrayList<>();
        List<URI> deletedFiles = new ArrayList<>();
        for (FileEvent event : params.getChanges()) {
            URI uri;
            try {
                uri = URI.create(event.getUri());
            }
            catch (IllegalArgumentException ex) {
                continue;
            }
            if (event.getType() == FileChangeType.Deleted) {
                deletedFiles.add(uri);
            }
            else {
                changedFiles.add(uri);
            }
        }
        languageServer.getAnalyser().checkChangedFiles(changedFiles, deletedFiles);
    }
    
}
