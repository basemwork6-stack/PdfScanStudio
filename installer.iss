; Inno Setup script — BSM Scanner installer (Arabic / English)
#define AppName "BSM Scanner"
#ifndef AppVersion
  #define AppVersion "3.9"
#endif
#define AppExe "BSMScanner.exe"

[Setup]
AppId={{6E2B1F7A-4C3D-4B8E-9A61-2F5D7C9E1B40}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher=Basem Al-Hammadi
DefaultDirName={autopf}\BSMScanner
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ShowLanguageDialog=yes
LanguageDetectionMethod=uilanguage
UsePreviousLanguage=no
OutputDir=installer_output
OutputBaseFilename=BSMScanner-Setup
SetupIconFile=assets\icon.ico
UninstallDisplayIcon={app}\{#AppExe}
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ChangesAssociations=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible

[Languages]
Name: "ar"; MessagesFile: "compiler:Languages\Arabic.isl"
Name: "en"; MessagesFile: "compiler:Default.isl"

[CustomMessages]
ar.AssocPdf=جعل BSM Scanner عارض PDF الافتراضي (فتح ملفات PDF بنقرة مزدوجة)
en.AssocPdf=Make BSM Scanner the default PDF viewer (open PDFs with a double-click)
ar.OpenDefaultApps=فتح إعدادات ويندوز لتأكيد البرنامج الافتراضي لملفات PDF
en.OpenDefaultApps=Open Windows settings to confirm the default PDF app
ar.Developer=برمجة: باسم الحمادي
en.Developer=Developed by Basem Al-Hammadi

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"
Name: "assocpdf"; Description: "{cm:AssocPdf}"

[InstallDelete]
; files of the previous version (PDF Scan Studio)
Type: files; Name: "{app}\PdfScanStudio.exe"
Type: filesandordirs; Name: "{app}\_internal"
Type: files; Name: "{autoprograms}\PDF Scan Studio.lnk"
Type: files; Name: "{autodesktop}\PDF Scan Studio.lnk"

[Files]
Source: "dist\BSMScanner\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#AppExe}"; Comment: "{cm:Developer}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExe}"; Tasks: desktopicon

[Registry]
; the language chosen in the installer becomes the app language
Root: HKCU; Subkey: "Software\BSMScanner\BSMScanner"; ValueType: string; ValueName: "language"; ValueData: "{language}"
; register as a PDF handler ("Open with" + Default apps)
Root: HKA; Subkey: "Software\Classes\BSMScanner.Document"; ValueType: string; ValueData: "PDF Document"; Flags: uninsdeletekey
Root: HKA; Subkey: "Software\Classes\BSMScanner.Document\DefaultIcon"; ValueType: string; ValueData: """{app}\{#AppExe}"",0"
Root: HKA; Subkey: "Software\Classes\BSMScanner.Document\shell\open\command"; ValueType: string; ValueData: """{app}\{#AppExe}"" ""%1"""
Root: HKA; Subkey: "Software\Classes\.pdf\OpenWithProgids"; ValueType: string; ValueName: "BSMScanner.Document"; ValueData: ""; Flags: uninsdeletevalue
Root: HKA; Subkey: "Software\Classes\Applications\{#AppExe}\SupportedTypes"; ValueType: string; ValueName: ".pdf"; ValueData: ""; Flags: uninsdeletekey
Root: HKA; Subkey: "Software\BSMScanner\Capabilities"; ValueType: string; ValueName: "ApplicationName"; ValueData: "{#AppName}"; Flags: uninsdeletekey
Root: HKA; Subkey: "Software\BSMScanner\Capabilities"; ValueType: string; ValueName: "ApplicationDescription"; ValueData: "PDF editor, scanner and printer"
Root: HKA; Subkey: "Software\BSMScanner\Capabilities\FileAssociations"; ValueType: string; ValueName: ".pdf"; ValueData: "BSMScanner.Document"
Root: HKA; Subkey: "Software\RegisteredApplications"; ValueType: string; ValueName: "BSMScanner"; ValueData: "Software\BSMScanner\Capabilities"; Flags: uninsdeletevalue
; Word, Excel and PowerPoint files: listed under "Open with" only, never taken as the default
Root: HKA; Subkey: "Software\Classes\BSMScanner.Office"; ValueType: string; ValueData: "Office Document"; Flags: uninsdeletekey
Root: HKA; Subkey: "Software\Classes\BSMScanner.Office\DefaultIcon"; ValueType: string; ValueData: """{app}\{#AppExe}"",0"
Root: HKA; Subkey: "Software\Classes\BSMScanner.Office\shell\open\command"; ValueType: string; ValueData: """{app}\{#AppExe}"" ""%1"""
Root: HKA; Subkey: "Software\Classes\.docx\OpenWithProgids"; ValueType: string; ValueName: "BSMScanner.Office"; ValueData: ""; Flags: uninsdeletevalue
Root: HKA; Subkey: "Software\Classes\.xlsx\OpenWithProgids"; ValueType: string; ValueName: "BSMScanner.Office"; ValueData: ""; Flags: uninsdeletevalue
Root: HKA; Subkey: "Software\Classes\.pptx\OpenWithProgids"; ValueType: string; ValueName: "BSMScanner.Office"; ValueData: ""; Flags: uninsdeletevalue
; default handler (takes effect where Windows allows it; Windows 10/11 ask the user to confirm)
Root: HKA; Subkey: "Software\Classes\.pdf"; ValueType: string; ValueName: ""; ValueData: "BSMScanner.Document"; Tasks: assocpdf

; remove the previous version's registrations
Root: HKA; Subkey: "Software\Classes\PdfScanStudio.Document"; ValueType: none; Flags: deletekey
Root: HKA; Subkey: "Software\Classes\.pdf\OpenWithProgids"; ValueType: none; ValueName: "PdfScanStudio.Document"; Flags: deletevalue
Root: HKA; Subkey: "Software\RegisteredApplications"; ValueType: none; ValueName: "PdfScanStudio"; Flags: deletevalue
Root: HKA; Subkey: "Software\PdfScanStudio\Capabilities"; ValueType: none; Flags: deletekey

[Run]
Filename: "ms-settings:defaultapps?registeredAppUser=BSMScanner"; Description: "{cm:OpenDefaultApps}"; Flags: shellexec postinstall nowait skipifsilent; Tasks: assocpdf
Filename: "{app}\{#AppExe}"; Description: "{cm:LaunchProgram,{#AppName}}"; Flags: nowait postinstall skipifsilent
