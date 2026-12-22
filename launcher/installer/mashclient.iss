; Script Inno Setup 6 — Installateur, Mise à jour, Réinstallation & Désinstalleur Windows MashClient (PureFPS)
; Installe MashClient par utilisateur (%LOCALAPPDATA%\Programs\MashClient) sans droits administrateur
; afin que l'Auto-Updater intégré puisse mettre à jour MashClient.exe en place sans élévation UAC.

#ifndef MyAppVersion
  #define MyAppVersion "1.0.0"
#endif

#define MyAppName "MashClient"
#define MyAppPublisher "MyMasha"
#define MyAppURL "https://github.com/MyMasha/ProjectFPS"
#define MyAppExeName "MashClient.exe"

[Setup]
AppId={{8E5F7B41-3C2A-4D9E-A86B-74C9F12E5B10}}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppVerName={#MyAppName} {#MyAppVersion}
AppPublisher={#MyAppPublisher}
AppPublisherURL={#MyAppURL}
AppSupportURL={#MyAppURL}/issues
AppUpdatesURL={#MyAppURL}/releases
DefaultDirName={autopf}\{#MyAppName}
DefaultGroupName={#MyAppName}
UsePreviousAppDir=yes
UsePreviousTasks=yes
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64
ArchitecturesInstallIn64BitMode=x64
LicenseFile=..\..\LICENSE
SetupIconFile=..\assets\mashclient.ico
UninstallDisplayIcon={app}\{#MyAppExeName}
UninstallDisplayName={#MyAppName} (Minecraft 1.8.9)
OutputBaseFilename=MashClient-Windows-Setup
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
CloseApplications=yes
CloseApplicationsFilter={#MyAppExeName}
RestartApplications=no
VersionInfoVersion={#MyAppVersion}.0
VersionInfoProductName={#MyAppName}
VersionInfoDescription=Installateur MashClient - Launcher for Minecraft 1.8.9

[Languages]
Name: "french"; MessagesFile: "compiler:Languages\French.isl"
Name: "english"; MessagesFile: "compiler:Default.isl"

[CustomMessages]
french.UninstallShortcutName=Désinstaller MashClient
english.UninstallShortcutName=Uninstall MashClient

french.MaintTitle=Maintenance de MashClient
english.MaintTitle=MashClient Maintenance

french.MaintSubtitle=MashClient est déjà installé sur cet ordinateur. Choisissez une action.
english.MaintSubtitle=MashClient is already installed on this computer. Choose an action.

french.MaintInstalledInfo=Installé : v%1  ->  Setup : v%2%nDossier : %3
english.MaintInstalledInfo=Installed: v%1  ->  Setup: v%2%nLocation: %3

french.MaintUpdateOption=Mettre à jour MashClient (v%1)
english.MaintUpdateOption=Update MashClient (v%1)

french.MaintUpdateDesc=Mise à jour rapide en place (conserve mondes, mods, comptes et réglages).
english.MaintUpdateDesc=Quick in-place update (keeps worlds, mods, accounts, and settings).

french.MaintReinstallOption=Réinstaller / Réparer MashClient
english.MaintReinstallOption=Reinstall / Repair MashClient

french.MaintReinstallDesc=Repasse par le choix du dossier et des raccourcis pour réparer l'installation.
english.MaintReinstallDesc=Walks through folder and shortcut options to repair the installation.

french.MaintUninstallOption=Désinstaller MashClient
english.MaintUninstallOption=Uninstall MashClient

french.MaintUninstallDesc=Supprime l'application, les raccourcis et l'entrée Windows.
english.MaintUninstallDesc=Removes the application, shortcuts, and Windows entry.

french.MaintPurgeDataCheck=Supprimer aussi %APPDATA%\.PureFPS (mondes solo, mods, réglages)
english.MaintPurgeDataCheck=Also delete %APPDATA%\.PureFPS (solo worlds, mods, settings)

french.BtnUninstall=Désinstaller
english.BtnUninstall=Uninstall

french.ConfirmUninstall=Voulez-vous vraiment désinstaller MashClient ?%nVos données Minecraft (%APPDATA%\.PureFPS) seront conservées.
english.ConfirmUninstall=Are you sure you want to uninstall MashClient?%nYour Minecraft data (%APPDATA%\.PureFPS) will be kept.

french.ConfirmUninstallPurge=ATTENTION : cette action va désinstaller MashClient ET supprimer définitivement %APPDATA%\.PureFPS (mondes solo, mods, comptes et paramètres).%n%nContinuer ?
english.ConfirmUninstallPurge=WARNING: this will uninstall MashClient AND permanently delete %APPDATA%\.PureFPS (solo worlds, mods, accounts, and settings).%n%nContinue?

french.UninstallSuccess=MashClient a été désinstallé avec succès.%nVos données Minecraft (%APPDATA%\.PureFPS) ont été conservées.
english.UninstallSuccess=MashClient has been uninstalled successfully.%nYour Minecraft data (%APPDATA%\.PureFPS) was kept.

french.UninstallSuccessPurged=MashClient et les données utilisateur (%APPDATA%\.PureFPS) ont été supprimés avec succès.
english.UninstallSuccessPurged=MashClient and user data (%APPDATA%\.PureFPS) have been removed successfully.

french.UninstallFailed=La désinstallation a échoué (code %1).
english.UninstallFailed=Uninstallation failed (exit code %1).

french.UninstallerMissing=Le désinstalleur installé est introuvable :%n%1
english.UninstallerMissing=The installed uninstaller could not be found:%n%1

french.UninsAskPurgeData=Voulez-vous aussi supprimer les données utilisateur de MashClient (%APPDATA%\.PureFPS : mondes solo, mods, comptes et réglages) ?%n%nCliquez sur Non pour conserver vos mondes.
english.UninsAskPurgeData=Do you also want to delete MashClient user data (%APPDATA%\.PureFPS: solo worlds, mods, accounts, and settings)?%n%nClick No to keep your worlds.

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[Files]
Source: "..\target\release\{#MyAppExeName}"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\..\LICENSE"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\..\THIRD_PARTY_LICENSES.md"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{autoprograms}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{autoprograms}\{cm:UninstallShortcutName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(MyAppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
Type: files; Name: "{app}\MashClient.exe.old"
Type: files; Name: "{app}\MashClient.exe.new"
Type: files; Name: "{app}\MashClient.exe.tmp"
Type: files; Name: "{app}\MashClient.exe.bak"
Type: dirifempty; Name: "{app}"

[Code]
const
  // AppId={{8E5F7B41-...}} escapes only {{ in Inno Setup, so Windows creates trailing }}_is1.
  UNINSTALL_REG_KEY_ACTUAL = 'Software\Microsoft\Windows\CurrentVersion\Uninstall\{8E5F7B41-3C2A-4D9E-A86B-74C9F12E5B10}}_is1';
  UNINSTALL_REG_KEY_SINGLE = 'Software\Microsoft\Windows\CurrentVersion\Uninstall\{8E5F7B41-3C2A-4D9E-A86B-74C9F12E5B10}_is1';
  WM_CLOSE = $0010;

var
  IsExistingInstall: Boolean;
  UninstallCompleted: Boolean;
  InstalledUninstallerExe: string;
  InstalledVersion: string;
  InstalledDir: string;
  SavedNextCaption: string;
  MaintenancePage: TWizardPage;
  RadioUpdate: TNewRadioButton;
  RadioReinstall: TNewRadioButton;
  RadioUninstall: TNewRadioButton;
  CheckPurgeData: TNewCheckBox;

function ExtractExePath(const RawCmd: string): string;
var
  S: string;
  EndQuote: Integer;
  ExePos: Integer;
begin
  Result := '';
  S := Trim(RawCmd);
  if S = '' then
    Exit;
  if S[1] = '"' then
  begin
    Delete(S, 1, 1);
    EndQuote := Pos('"', S);
    if EndQuote > 0 then
      Result := Trim(Copy(S, 1, EndQuote - 1))
    else
      Result := Trim(S);
  end
  else
  begin
    ExePos := Pos('.exe', Lowercase(S));
    if ExePos > 0 then
      Result := Trim(Copy(S, 1, ExePos + 3))
    else
      Result := Trim(RemoveQuotes(S));
  end;
end;

function QueryUninstallKey(const RootKey: Integer; const SubKey: string): Boolean;
var
  RawUninst: string;
  DispVer: string;
  InstLoc: string;
  ExePath: string;
begin
  Result := False;
  RawUninst := '';
  if not RegQueryStringValue(RootKey, SubKey, 'UninstallString', RawUninst) then
    Exit;
  ExePath := ExtractExePath(RawUninst);
  if (ExePath = '') or (not FileExists(ExePath)) then
    Exit;
  DispVer := '';
  InstLoc := '';
  RegQueryStringValue(RootKey, SubKey, 'DisplayVersion', DispVer);
  RegQueryStringValue(RootKey, SubKey, 'InstallLocation', InstLoc);
  InstalledUninstallerExe := ExePath;
  if DispVer <> '' then
    InstalledVersion := DispVer
  else
    InstalledVersion := '?';
  if InstLoc <> '' then
    InstalledDir := RemoveBackslashUnlessRoot(InstLoc)
  else
    InstalledDir := RemoveBackslashUnlessRoot(ExtractFileDir(ExePath));
  Result := True;
end;

procedure DetectExistingInstallation;
var
  FallbackExe: string;
begin
  IsExistingInstall := False;
  InstalledUninstallerExe := '';
  InstalledVersion := '';
  InstalledDir := '';
  if QueryUninstallKey(HKCU, UNINSTALL_REG_KEY_ACTUAL) or QueryUninstallKey(HKCU, UNINSTALL_REG_KEY_SINGLE) or QueryUninstallKey(HKLM, UNINSTALL_REG_KEY_ACTUAL) or QueryUninstallKey(HKLM, UNINSTALL_REG_KEY_SINGLE) then
  begin
    IsExistingInstall := True;
    Exit;
  end;
  FallbackExe := ExpandConstant('{localappdata}\Programs\{#MyAppName}\unins000.exe');
  if FileExists(FallbackExe) then
  begin
    InstalledUninstallerExe := FallbackExe;
    InstalledVersion := '?';
    InstalledDir := RemoveBackslashUnlessRoot(ExtractFileDir(FallbackExe));
    IsExistingInstall := True;
  end;
end;

procedure UpdateNextButtonForMaintenance;
begin
  if not Assigned(MaintenancePage) or not Assigned(RadioUninstall) then
    Exit;
  if WizardForm.CurPageID = MaintenancePage.ID then
  begin
    if RadioUninstall.Checked then
      WizardForm.NextButton.Caption := CustomMessage('BtnUninstall')
    else if SavedNextCaption <> '' then
      WizardForm.NextButton.Caption := SavedNextCaption;
  end
  else if SavedNextCaption <> '' then
    WizardForm.NextButton.Caption := SavedNextCaption;
end;

procedure OnMaintenanceChoiceChanged(Sender: TObject);
begin
  if Assigned(CheckPurgeData) and Assigned(RadioUninstall) then
  begin
    CheckPurgeData.Enabled := RadioUninstall.Checked;
    if not RadioUninstall.Checked then
      CheckPurgeData.Checked := False;
  end;
  UpdateNextButtonForMaintenance;
end;

procedure InitializeWizard;
var
  StatusLabel: TNewStaticText;
  UpdateDesc: TNewStaticText;
  ReinstallDesc: TNewStaticText;
  UninstallDesc: TNewStaticText;
  SameVersion: Boolean;
  Y: Integer;
begin
  UninstallCompleted := False;
  SavedNextCaption := WizardForm.NextButton.Caption;
  DetectExistingInstallation;

  if IsExistingInstall and (not WizardSilent) then
  begin
    SameVersion := (InstalledVersion = '{#MyAppVersion}');
    MaintenancePage := CreateCustomPage(wpWelcome, CustomMessage('MaintTitle'), CustomMessage('MaintSubtitle'));

    Y := 0;
    StatusLabel := TNewStaticText.Create(MaintenancePage);
    StatusLabel.Parent := MaintenancePage.Surface;
    StatusLabel.Left := 0;
    StatusLabel.Top := Y;
    StatusLabel.Width := MaintenancePage.SurfaceWidth;
    StatusLabel.AutoSize := False;
    StatusLabel.Height := ScaleY(30);
    StatusLabel.WordWrap := True;
    StatusLabel.Caption := FmtMessage(CustomMessage('MaintInstalledInfo'), [InstalledVersion, '{#MyAppVersion}', InstalledDir]);
    Y := Y + StatusLabel.Height + ScaleY(8);

    RadioUpdate := TNewRadioButton.Create(MaintenancePage);
    RadioUpdate.Parent := MaintenancePage.Surface;
    RadioUpdate.Left := 0;
    RadioUpdate.Top := Y;
    RadioUpdate.Width := MaintenancePage.SurfaceWidth;
    RadioUpdate.Height := ScaleY(18);
    RadioUpdate.Caption := FmtMessage(CustomMessage('MaintUpdateOption'), ['{#MyAppVersion}']);
    RadioUpdate.Font.Style := [fsBold];
    RadioUpdate.Checked := not SameVersion;
    RadioUpdate.OnClick := @OnMaintenanceChoiceChanged;
    Y := Y + RadioUpdate.Height + ScaleY(1);

    UpdateDesc := TNewStaticText.Create(MaintenancePage);
    UpdateDesc.Parent := MaintenancePage.Surface;
    UpdateDesc.Left := ScaleX(20);
    UpdateDesc.Top := Y;
    UpdateDesc.Width := MaintenancePage.SurfaceWidth - ScaleX(20);
    UpdateDesc.AutoSize := False;
    UpdateDesc.Height := ScaleY(26);
    UpdateDesc.WordWrap := True;
    UpdateDesc.Caption := CustomMessage('MaintUpdateDesc');
    Y := Y + UpdateDesc.Height + ScaleY(6);

    RadioReinstall := TNewRadioButton.Create(MaintenancePage);
    RadioReinstall.Parent := MaintenancePage.Surface;
    RadioReinstall.Left := 0;
    RadioReinstall.Top := Y;
    RadioReinstall.Width := MaintenancePage.SurfaceWidth;
    RadioReinstall.Height := ScaleY(18);
    RadioReinstall.Caption := CustomMessage('MaintReinstallOption');
    RadioReinstall.Font.Style := [fsBold];
    RadioReinstall.Checked := SameVersion;
    RadioReinstall.OnClick := @OnMaintenanceChoiceChanged;
    Y := Y + RadioReinstall.Height + ScaleY(1);

    ReinstallDesc := TNewStaticText.Create(MaintenancePage);
    ReinstallDesc.Parent := MaintenancePage.Surface;
    ReinstallDesc.Left := ScaleX(20);
    ReinstallDesc.Top := Y;
    ReinstallDesc.Width := MaintenancePage.SurfaceWidth - ScaleX(20);
    ReinstallDesc.AutoSize := False;
    ReinstallDesc.Height := ScaleY(26);
    ReinstallDesc.WordWrap := True;
    ReinstallDesc.Caption := CustomMessage('MaintReinstallDesc');
    Y := Y + ReinstallDesc.Height + ScaleY(6);

    RadioUninstall := TNewRadioButton.Create(MaintenancePage);
    RadioUninstall.Parent := MaintenancePage.Surface;
    RadioUninstall.Left := 0;
    RadioUninstall.Top := Y;
    RadioUninstall.Width := MaintenancePage.SurfaceWidth;
    RadioUninstall.Height := ScaleY(18);
    RadioUninstall.Caption := CustomMessage('MaintUninstallOption');
    RadioUninstall.Font.Style := [fsBold];
    RadioUninstall.Checked := False;
    RadioUninstall.OnClick := @OnMaintenanceChoiceChanged;
    Y := Y + RadioUninstall.Height + ScaleY(1);

    UninstallDesc := TNewStaticText.Create(MaintenancePage);
    UninstallDesc.Parent := MaintenancePage.Surface;
    UninstallDesc.Left := ScaleX(20);
    UninstallDesc.Top := Y;
    UninstallDesc.Width := MaintenancePage.SurfaceWidth - ScaleX(20);
    UninstallDesc.AutoSize := False;
    UninstallDesc.Height := ScaleY(18);
    UninstallDesc.WordWrap := True;
    UninstallDesc.Caption := CustomMessage('MaintUninstallDesc');
    Y := Y + UninstallDesc.Height + ScaleY(4);

    CheckPurgeData := TNewCheckBox.Create(MaintenancePage);
    CheckPurgeData.Parent := MaintenancePage.Surface;
    CheckPurgeData.Left := ScaleX(20);
    CheckPurgeData.Top := Y;
    CheckPurgeData.Width := MaintenancePage.SurfaceWidth - ScaleX(20);
    CheckPurgeData.Height := ScaleY(26);
    CheckPurgeData.Caption := CustomMessage('MaintPurgeDataCheck');
    CheckPurgeData.Checked := False;
    CheckPurgeData.Enabled := False;
  end;
end;

procedure CurPageChanged(CurPageID: Integer);
begin
  if Assigned(MaintenancePage) and (CurPageID <> MaintenancePage.ID) and (SavedNextCaption <> '') then
    WizardForm.NextButton.Caption := SavedNextCaption
  else
    UpdateNextButtonForMaintenance;
end;

function ShouldSkipPage(PageID: Integer): Boolean;
begin
  Result := False;
  if IsExistingInstall and Assigned(MaintenancePage) and Assigned(RadioUpdate) then
  begin
    if (PageID <> MaintenancePage.ID) and RadioUpdate.Checked then
    begin
      if (PageID = wpLicense) or (PageID = wpSelectDir) or (PageID = wpSelectTasks) then
        Result := True;
    end;
  end;
end;

function NextButtonClick(CurPageID: Integer): Boolean;
var
  PurgeData: Boolean;
  ConfirmText: string;
  ConfirmFlags: Integer;
  ResultCode: Integer;
  DataDir: string;
begin
  Result := True;
  if (not IsExistingInstall) or (not Assigned(MaintenancePage)) or (CurPageID <> MaintenancePage.ID) then
    Exit;
  if (not Assigned(RadioUninstall)) or (not RadioUninstall.Checked) then
    Exit;

  Result := False;

  if not FileExists(InstalledUninstallerExe) then
  begin
    MsgBox(FmtMessage(CustomMessage('UninstallerMissing'), [InstalledUninstallerExe]), mbError, MB_OK);
    Exit;
  end;

  PurgeData := Assigned(CheckPurgeData) and CheckPurgeData.Checked;
  if PurgeData then
  begin
    ConfirmText := FmtMessage(CustomMessage('ConfirmUninstallPurge'), []);
    ConfirmFlags := MB_YESNO or MB_DEFBUTTON2;
  end
  else
  begin
    ConfirmText := FmtMessage(CustomMessage('ConfirmUninstall'), []);
    ConfirmFlags := MB_YESNO;
  end;

  if MsgBox(ConfirmText, mbConfirmation, ConfirmFlags) <> IDYES then
    Exit;

  Exec(ExpandConstant('{sys}\taskkill.exe'), '/F /IM {#MyAppExeName}', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);

  if not Exec(InstalledUninstallerExe, '/SILENT /NORESTART /SUPPRESSMSGBOXES', '', SW_SHOWNORMAL, ewWaitUntilTerminated, ResultCode) then
  begin
    MsgBox(FmtMessage(CustomMessage('UninstallFailed'), [IntToStr(ResultCode)]), mbError, MB_OK);
    Exit;
  end;

  if ResultCode <> 0 then
  begin
    MsgBox(FmtMessage(CustomMessage('UninstallFailed'), [IntToStr(ResultCode)]), mbError, MB_OK);
    Exit;
  end;

  if PurgeData then
  begin
    DataDir := ExpandConstant('{userappdata}\.PureFPS');
    if DirExists(DataDir) then
      DelTree(DataDir, True, True, True);
  end;

  if (InstalledDir <> '') and DirExists(InstalledDir) then
    RemoveDir(InstalledDir);

  UninstallCompleted := True;
  if PurgeData then
    MsgBox(FmtMessage(CustomMessage('UninstallSuccessPurged'), []), mbInformation, MB_OK)
  else
    MsgBox(FmtMessage(CustomMessage('UninstallSuccess'), []), mbInformation, MB_OK);

  PostMessage(WizardForm.Handle, WM_CLOSE, 0, 0);
end;

procedure CancelButtonClick(CurPageID: Integer; var Cancel, Confirm: Boolean);
begin
  if UninstallCompleted then
  begin
    Cancel := True;
    Confirm := False;
  end;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  DataDir: string;
begin
  if (CurUninstallStep = usPostUninstall) and (not UninstallSilent) then
  begin
    DataDir := ExpandConstant('{userappdata}\.PureFPS');
    if DirExists(DataDir) then
    begin
      if MsgBox(FmtMessage(CustomMessage('UninsAskPurgeData'), []), mbConfirmation, MB_YESNO or MB_DEFBUTTON2) = IDYES then
      begin
        DelTree(DataDir, True, True, True);
      end;
    end;
  end;
end;
