import UIKit
import SwiftUI
import Shared
import UniformTypeIdentifiers

private extension Notification.Name {
    static let requestSettingsImport = Notification.Name("RedefineNCMRequestSettingsImport")
    static let settingsImported = Notification.Name("RedefineNCMSettingsImported")
    static let requestSettingsExport = Notification.Name("RedefineNCMRequestSettingsExport")
    static let settingsImportFailed = Notification.Name("RedefineNCMSettingsImportFailed")
    static let settingsExportFailed = Notification.Name("RedefineNCMSettingsExportFailed")
}

private let settingsBackupByteLimit = 32 * 1024 * 1024
private let settingsBackupQueue = DispatchQueue(label: "RedefineNCM.SettingsBackup", qos: .userInitiated)

private func readSettingsBackup(_ url: URL) throws -> String {
    let accessing = url.startAccessingSecurityScopedResource()
    defer { if accessing { url.stopAccessingSecurityScopedResource() } }
    var coordinationError: NSError?
    var result: Result<String, Error> = .failure(CocoaError(.fileReadUnknown))
    NSFileCoordinator(filePresenter: nil).coordinate(readingItemAt: url, options: [], error: &coordinationError) { fileURL in
        result = Result {
            let metadata = try fileURL.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
            guard metadata.isRegularFile == true, (metadata.fileSize ?? 0) <= settingsBackupByteLimit else {
                throw CocoaError(.fileReadTooLarge)
            }
            let file = try FileHandle(forReadingFrom: fileURL)
            defer { try? file.close() }
            var data = Data()
            while let chunk = try file.read(upToCount: min(65_536, settingsBackupByteLimit - data.count + 1)), !chunk.isEmpty {
                guard chunk.count <= settingsBackupByteLimit - data.count else { throw CocoaError(.fileReadTooLarge) }
                data.append(chunk)
            }
            guard let text = String(data: data, encoding: .utf8) else { throw CocoaError(.fileReadCorruptFile) }
            return text
        }
    }
    if let coordinationError { throw coordinationError }
    return try result.get()
}

private struct SettingsBackupDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.json] }
    let data: Data

    init(data: Data) {
        self.data = data
    }

    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents, data.count <= settingsBackupByteLimit else {
            throw CocoaError(.fileReadTooLarge)
        }
        self.data = data
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}

struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Self.Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Self.Context) {}
}

struct ContentView: View {
    @State private var importingSettings = false
    @State private var importRequest: String?
    @State private var exportingSettings = false
    @State private var exportDocument = SettingsBackupDocument(data: Data())

    var body: some View {
        ComposeView()
            .ignoresSafeArea()
            .onOpenURL { url in
                guard url.scheme?.lowercased() == "redefinencm",
                      url.host?.lowercased() == "nowplaying" else { return }
                AppNavigationRequests.shared.openNowPlaying()
            }
            .onReceive(NotificationCenter.default.publisher(for: .requestSettingsImport)) { _ in
                importingSettings = true
            }
            .fileImporter(
                isPresented: $importingSettings,
                allowedContentTypes: [.json],
                allowsMultipleSelection: false
            ) { result in
                guard let request = importRequest else { return }
                importRequest = nil
                let urls: [URL]
                switch result {
                case .success(let chosen):
                    urls = chosen
                case .failure(let error):
                    // Cancelling is not a failure; anything else is reported, not swallowed.
                    if (error as? CocoaError)?.code != .userCancelled {
                        NotificationCenter.default.post(name: .settingsImportFailed, object: nil, userInfo: ["request": request])
                    }
                    return
                }
                guard let url = urls.first else { return }
                settingsBackupQueue.async {
                    let result = Result { try readSettingsBackup(url) }
                    DispatchQueue.main.async {
                        switch result {
                        case .success(let json):
                            NotificationCenter.default.post(name: .settingsImported, object: nil, userInfo: ["json": json, "request": request])
                        case .failure:
                            NotificationCenter.default.post(name: .settingsImportFailed, object: nil, userInfo: ["request": request])
                        }
                    }
                }
            }
            .onReceive(NotificationCenter.default.publisher(for: .requestSettingsExport)) { note in
                guard let json = note.userInfo?["json"] as? String else { return }
                settingsBackupQueue.async {
                    let data = json.utf8.count <= settingsBackupByteLimit ? Data(json.utf8) : nil
                    DispatchQueue.main.async {
                        guard let data else {
                            NotificationCenter.default.post(name: .settingsExportFailed, object: nil)
                            return
                        }
                        exportDocument = SettingsBackupDocument(data: data)
                        exportingSettings = true
                    }
                }
            }
            .fileExporter(
                isPresented: $exportingSettings,
                document: exportDocument,
                contentType: .json,
                defaultFilename: "RedefineNCM_KMP_settings"
            ) { result in
                if case .failure(let error) = result, (error as? CocoaError)?.code != .userCancelled {
                    NotificationCenter.default.post(name: .settingsExportFailed, object: nil)
                }
            }
    }
}
