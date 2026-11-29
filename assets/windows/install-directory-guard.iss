{ Read-only destination check, included inside concat.iss [Code].
  No registry repair, MSI maintenance, installation movement or removal. }
const
  BkInnoKey = 'Software\Microsoft\Windows\CurrentVersion\Uninstall\{A8DCE4CA-3E70-4263-9ED8-319D23851DC4}_is1';
  LegacyInnoKey = 'Software\Microsoft\Windows\CurrentVersion\Uninstall\{7B1E5C3A-3B9E-4F0B-9C6D-2F1D0C0A0C47}_is1';
  LegacyMsiUpgradeCode = '{6C4D5D8E-9B2A-4F3B-8E1C-5A7D2B9F0C11}';
  BkMsiUpgradeCode = '{AEDD80DC-6922-4484-AD43-3A8EF1D322B7}';

type
  TGuardFindData = record
    Attributes: DWORD;
    CreationTime, LastAccessTime, LastWriteTime: TFileTime;
    SizeHigh, SizeLow, Reserved0, Reserved1: DWORD;
    FileName: array[0..259] of Char;
    AlternateFileName: array[0..13] of Char;
  end;

function GuardGetFileAttributes(Name: String): DWORD;
  external 'GetFileAttributesW@kernel32.dll stdcall setuponly';
function GuardCreateFile(Name: String; Access, Sharing: DWORD;
  Security: THandle; Creation, Flags: DWORD; Template: THandle): THandle;
  external 'CreateFileW@kernel32.dll stdcall setuponly';
function GuardGetFinalPath(Handle: THandle; Buffer: String;
  Capacity, Flags: DWORD): DWORD;
  external 'GetFinalPathNameByHandleW@kernel32.dll stdcall setuponly';
function GuardCloseHandle(Handle: THandle): BOOL;
  external 'CloseHandle@kernel32.dll stdcall setuponly';
function GuardRegOpen(Root: THandle; Subkey: String; Options, Access: DWORD;
  var Handle: THandle): LongInt;
  external 'RegOpenKeyExW@advapi32.dll stdcall setuponly';
function GuardRegClose(Handle: THandle): LongInt;
  external 'RegCloseKey@advapi32.dll stdcall setuponly';
function GuardFindFirst(Name: String; var Data: TGuardFindData): THandle;
  external 'FindFirstFileW@kernel32.dll stdcall setuponly';
function GuardFindNext(Handle: THandle; var Data: TGuardFindData): BOOL;
  external 'FindNextFileW@kernel32.dll stdcall setuponly';
function GuardFindClose(Handle: THandle): BOOL;
  external 'FindClose@kernel32.dll stdcall setuponly';

function GuardPlainFile(const Path: String): Boolean;
var
  Attr: DWORD;
begin
  Attr := GuardGetFileAttributes('\\?\' + Path);
  Result := (Attr <> $FFFFFFFF) and ((Attr and $410) = 0);
end;

function GuardCanonicalDirectory(const Value: String;
  var Canonical: String; var Exists: Boolean): Boolean;
var
  Path, Current, Nearest, Missing, Part, Buffer: String;
  I, Start: Integer;
  Attr, Count: DWORD;
  Error: LongInt;
  Handle: THandle;
begin
  Result := False;
  Canonical := '';
  Exists := False;
  { Only ordinary, absolute local-drive paths. No relative/device/UNC paths,
    dot segments, trailing-dot/space aliases, wildcards or alternate streams. }
  Path := RemoveBackslashUnlessRoot(Value);
  if Length(Path) < 3 then Exit;
  if (Path[2] <> ':') or (Path[3] <> '\') then Exit;
  if Pos(UpperCase(Copy(Path, 1, 1)), 'ABCDEFGHIJKLMNOPQRSTUVWXYZ') = 0 then Exit;
  Current := Copy(Path, 1, 3);
  Nearest := '';
  Missing := '';
  Start := 4;
  for I := 4 to Length(Path) + 1 do begin
    if (I > Length(Path)) or (Copy(Path, I, 1) = '\') then begin
      Part := Copy(Path, Start, I - Start);
      if (Part = '') and (Length(Path) > 3) then Exit;
      if Part <> '' then begin
        if (Part = '.') or (Part = '..') or
          (Copy(Part, Length(Part), 1) = '.') or
          (Copy(Part, Length(Part), 1) = ' ') then Exit;
        if (Pos('/', Part) > 0) or (Pos(':', Part) > 0) or
          (Pos('*', Part) > 0) or (Pos('?', Part) > 0) or
          (Pos('"', Part) > 0) or (Pos('<', Part) > 0) or
          (Pos('>', Part) > 0) or (Pos('|', Part) > 0) then Exit;
      end;
      Start := I + 1;
    end;
  end;
  { Check every existing ancestor, including the drive root. Opening only the
    leaf would miss a junction above a new, currently nonexistent directory. }
  I := 3;
  while I <= Length(Path) do begin
    Current := Copy(Path, 1, I);
    Attr := GuardGetFileAttributes('\\?\' + Current);
    if Attr = $FFFFFFFF then begin
      Error := DLLGetLastError;
      if (Error <> 2) and (Error <> 3) then Exit;
      if Nearest = '' then Exit;
      Missing := Copy(Path, Length(RemoveBackslash(Nearest)) + 1, Length(Path));
      Break;
    end;
    if ((Attr and $10) = 0) or ((Attr and $400) <> 0) then Exit;
    Nearest := Current;
    if I = Length(Path) then Break;
    I := I + 1;
    while (I < Length(Path)) and (Copy(Path, I + 1, 1) <> '\') do
      I := I + 1;
  end;
  Handle := GuardCreateFile('\\?\' + Nearest, 0, 7, 0, 3, $02200000, 0);
  if Handle = THandle(-1) then Exit;
  try
    SetLength(Buffer, 32768);
    { Volume GUID form makes drive aliases and 8.3 spellings comparable. }
    Count := GuardGetFinalPath(Handle, Buffer, Length(Buffer), 1);
    if (Count = 0) or (Count >= DWORD(Length(Buffer))) then Exit;
    SetLength(Buffer, Count);
    if CompareText(Copy(Buffer, 1, 11), '\\?\Volume{') <> 0 then Exit;
    Canonical := RemoveBackslash(Buffer) + Missing;
    Exists := Missing = '';
    Result := True;
  finally
    GuardCloseHandle(Handle);
  end;
end;

function GuardOverlaps(const A, B: String): Boolean;
begin
  Result := (CompareText(A, B) = 0) or
    (CompareText(Copy(A, 1, Length(B) + 1), B + '\') = 0) or
    (CompareText(Copy(B, 1, Length(A) + 1), A + '\') = 0);
end;

function GuardDirectoryContents(const Path: String; EmptyOnly: Boolean): Boolean;
var
  Pending: TStringList;
  Directory, Name, RootCanonical, DirectoryCanonical: String;
  Data: TGuardFindData;
  Handle: THandle;
  I, Seen: Integer;
  More: Boolean;
  Exists: Boolean;
  Error: LongInt;
begin
  Result := False;
  if not GuardCanonicalDirectory(Path, RootCanonical, Exists) then Exit;
  if not Exists then Exit;
  Pending := TStringList.Create;
  try
    Pending.Add(Path);
    Seen := 0;
    while Pending.Count > 0 do begin
      Directory := Pending[Pending.Count - 1];
      Pending.Delete(Pending.Count - 1);
      if not GuardCanonicalDirectory(Directory, DirectoryCanonical, Exists) then Exit;
      if not Exists then Exit;
      if (CompareText(DirectoryCanonical, RootCanonical) <> 0) and
        (CompareText(Copy(DirectoryCanonical, 1, Length(RootCanonical) + 1),
          RootCanonical + '\') <> 0) then Exit;
      Handle := GuardFindFirst('\\?\' + AddBackslash(Directory) + '*', Data);
      if Handle = THandle(-1) then begin
        Error := DLLGetLastError;
        if Error <> 2 then Exit;
      end else begin
        try
          More := True;
          while More do begin
            Name := '';
            for I := 0 to 259 do begin
              if Data.FileName[I] = #0 then Break;
              Name := Name + Data.FileName[I];
            end;
            if (Name <> '.') and (Name <> '..') then begin
              if EmptyOnly then Exit;
              { An owned root does not authorize writing through a junction
                or symlink inside it. Never descend through a reparse point. }
              if (Name = '') or ((Data.Attributes and $400) <> 0) then Exit;
              Seen := Seen + 1;
              if Seen > 100000 then Exit;
              if (Data.Attributes and $10) <> 0 then
                Pending.Add(AddBackslash(Directory) + Name);
            end;
            More := GuardFindNext(Handle, Data);
            if not More then begin
              Error := DLLGetLastError;
              if Error <> 18 then Exit;
            end;
          end;
        finally
          GuardFindClose(Handle);
        end;
      end;
    end;
    Result := True;
  finally
    Pending.Free;
  end;
end;

function GuardAddProtected(const Path: String; Roots: TStringList): Boolean;
var
  Canonical: String;
  Exists: Boolean;
begin
  Result := GuardCanonicalDirectory(Path, Canonical, Exists);
  if Result then Roots.Add(Canonical);
end;

function GuardKeyState(RawRoot: THandle; View: DWORD;
  const Key: String; var Present: Boolean): Boolean;
var
  Handle: THandle;
  Status: LongInt;
begin
  { A denied registry read is not evidence that the installation is absent. }
  Status := GuardRegOpen(RawRoot, Key, 0, 1 or View, Handle);
  Present := Status = 0;
  if Present then GuardRegClose(Handle);
  Result := Present or (Status = 2) or (Status = 3);
end;

function GuardOwnEvidence(const Path, UninstallCommand: String): Boolean;
var
  Uninstaller, Name, Canonical, UninstallDir: String;
  Exists: Boolean;
begin
  Result := False;
  Uninstaller := RemoveQuotes(UninstallCommand);
  Name := ExtractFileName(Uninstaller);
  if (Length(Name) <> 12) or (CompareText(Copy(Name, 1, 5), 'unins') <> 0) or
    (CompareText(Copy(Name, 9, 4), '.exe') <> 0) then Exit;
  if (Pos(Copy(Name, 6, 1), '0123456789') = 0) or
    (Pos(Copy(Name, 7, 1), '0123456789') = 0) or
    (Pos(Copy(Name, 8, 1), '0123456789') = 0) then Exit;
  if not GuardCanonicalDirectory(Path, Canonical, Exists) then Exit;
  if not Exists then Exit;
  if not GuardCanonicalDirectory(ExtractFileDir(Uninstaller), UninstallDir, Exists) then Exit;
  if not Exists or (CompareText(Canonical, UninstallDir) <> 0) then Exit;
  Result := GuardPlainFile(AddBackslash(Path) + 'concat.exe') and
    GuardPlainFile(Uninstaller) and
    GuardPlainFile(ChangeFileExt(Uninstaller, '.dat'));
end;

function GuardReadInno(RawRoot: THandle; ReadRoot: Integer; View: DWORD;
  Selected, SameScope: Boolean; Roots, OtherViewRoots: TStringList;
  var OwnDir: String): Boolean;
var
  Present, Exists: Boolean;
  Path, Alternate, Canonical, Other, UninstallCommand: String;
begin
  Result := False;
  if not GuardKeyState(RawRoot, View, LegacyInnoKey, Present) then Exit;
  if Present then begin
    Path := '';
    RegQueryStringValue(ReadRoot, LegacyInnoKey, 'Inno Setup: App Path', Path);
    Alternate := '';
    RegQueryStringValue(ReadRoot, LegacyInnoKey, 'InstallLocation', Alternate);
    if Path = '' then Path := Alternate;
    if not GuardAddProtected(Path, Roots) then Exit;
    if (Alternate <> '') and not GuardAddProtected(Alternate, Roots) then Exit;
  end;
  if not GuardKeyState(RawRoot, View, BkInnoKey, Present) then Exit;
  if Present then begin
    if not RegQueryStringValue(ReadRoot, BkInnoKey, 'Inno Setup: App Path', Path) then Exit;
    if not GuardCanonicalDirectory(Path, Canonical, Exists) then Exit;
    if Selected then begin
      if not Exists then Exit;
      if not RegQueryStringValue(ReadRoot, BkInnoKey, 'UninstallString', UninstallCommand) then Exit;
      if not GuardOwnEvidence(Path, UninstallCommand) then Exit;
      Alternate := '';
      if RegQueryStringValue(ReadRoot, BkInnoKey, 'InstallLocation', Alternate) then begin
        if not GuardCanonicalDirectory(Alternate, Other, Exists) then Exit;
        if CompareText(Canonical, Other) <> 0 then Exit;
      end;
      if (OwnDir <> '') and (CompareText(OwnDir, Canonical) <> 0) then Exit;
      OwnDir := Canonical;
    end else if SameScope then
      OtherViewRoots.Add(Canonical)
    else
      { Another privilege context cannot be adopted in place. }
      Roots.Add(Canonical);
  end;
  Result := True;
end;

function GuardReadMsiFamily(Installer: Variant; const UpgradeCode: String;
  Roots: TStringList): Boolean;
var
  Products, Database, Query, Row: Variant;
  I, Divider: Integer;
  Product, Location, PackagePath, Name, Component, Executable: String;
  FoundExecutable: Boolean;
begin
  Result := False;
  Products := Installer.RelatedProducts[UpgradeCode];
  for I := 0 to Products.Count - 1 do begin
    Product := Products.Item[I];
    Location := Installer.ProductInfo[Product, 'InstallLocation'];
    if Location <> '' then begin
      if not GuardAddProtected(Location, Roots) then Exit;
    end else begin
      { The shipped upstream MSI omits ARPINSTALLLOCATION. Read its cached
        database without executing, repairing or committing anything. Match
        the executable's file keypath, not the shortcut's registry keypath. }
      PackagePath := Installer.ProductInfo[Product, 'LocalPackage'];
      if PackagePath = '' then Exit;
      Database := Installer.OpenDatabase(PackagePath, 0);
      Query := Database.OpenView('SELECT `Component`.`ComponentId`, `File`.`FileName` FROM `Component`, `File` WHERE `Component`.`KeyPath` = `File`.`File` AND `File`.`Component_` = `Component`.`Component`');
      Query.Execute();
      Row := Query.Fetch();
      FoundExecutable := False;
      while not VarIsClear(Row) do begin
        Name := Row.StringData[2];
        Divider := Pos('|', Name);
        if Divider > 0 then Name := Copy(Name, Divider + 1, Length(Name));
        if CompareText(Name, 'concat.exe') = 0 then begin
          Component := Row.StringData[1];
          if Component = '' then Exit;
          Executable := Installer.ComponentPath[Product, Component];
          if CompareText(ExtractFileName(Executable), 'concat.exe') <> 0 then Exit;
          if not GuardAddProtected(ExtractFileDir(Executable), Roots) then Exit;
          FoundExecutable := True;
        end;
        Row := Query.Fetch();
      end;
      Query.Close();
      if not FoundExecutable then Exit;
    end;
  end;
  Result := True;
end;

function GuardCollectInstalled(Roots: TStringList; var OwnDir: String): Boolean;
var
  Installer: Variant;
  OtherViewRoots: TStringList;
  I: Integer;
begin
  Result := False;
  OwnDir := '';
  { Reserve upstream defaults as well as its actual registered custom paths. }
  if not GuardAddProtected(ExpandConstant('{commonpf32}\Concat'), Roots) then Exit;
  if not GuardAddProtected(ExpandConstant('{userpf}\Concat'), Roots) then Exit;
  if IsWin64 then
    if not GuardAddProtected(ExpandConstant('{commonpf64}\Concat'), Roots) then Exit;
  OtherViewRoots := TStringList.Create;
  try
    if not GuardReadInno(HKCU, HKCU32, $200,
      not IsAdminInstallMode and not Is64BitInstallMode, not IsAdminInstallMode,
      Roots, OtherViewRoots, OwnDir) then Exit;
    if not GuardReadInno(HKLM, HKLM32, $200,
      IsAdminInstallMode and not Is64BitInstallMode, IsAdminInstallMode,
      Roots, OtherViewRoots, OwnDir) then Exit;
    if IsWin64 then begin
      if not GuardReadInno(HKCU, HKCU64, $100,
        not IsAdminInstallMode and Is64BitInstallMode, not IsAdminInstallMode,
        Roots, OtherViewRoots, OwnDir) then Exit;
      if not GuardReadInno(HKLM, HKLM64, $100,
        IsAdminInstallMode and Is64BitInstallMode, IsAdminInstallMode,
        Roots, OtherViewRoots, OwnDir) then Exit;
    end;
    { Some HKCU keys are shared between views. The selected registration must
      still prove ownership; seeing that identical key twice is not a clash. }
    for I := 0 to OtherViewRoots.Count - 1 do
      if (OwnDir = '') or (CompareText(OwnDir, OtherViewRoots[I]) <> 0) then
        Roots.Add(OtherViewRoots[I]);
  finally
    OtherViewRoots.Free;
  end;
  Installer := CreateOleObject('WindowsInstaller.Installer');
  if not GuardReadMsiFamily(Installer, LegacyMsiUpgradeCode, Roots) then Exit;
  { Cross-installer ownership is not an Inno upgrade authorization. }
  if not GuardReadMsiFamily(Installer, BkMsiUpgradeCode, Roots) then Exit;
  Result := True;
end;

function GuardDestinationAllowed(const Path: String;
  Roots: TStringList; const OwnDir: String): Boolean;
var
  Canonical, Rechecked: String;
  Exists, StillExists: Boolean;
  I: Integer;
begin
  Result := False;
  { A drive root is never an application installation directory. }
  if Length(RemoveBackslashUnlessRoot(Path)) <= 3 then Exit;
  if not GuardCanonicalDirectory(Path, Canonical, Exists) then Exit;
  for I := 0 to Roots.Count - 1 do
    if GuardOverlaps(Canonical, Roots[I]) then Exit;
  if OwnDir <> '' then begin
    { Preserve UsePreviousAppDir: an existing identity cannot be silently
      repointed to a new folder, even if that other folder is empty. }
    if Exists and (CompareText(Canonical, OwnDir) = 0) then
      Result := GuardDirectoryContents(Path, False);
    Exit;
  end;
  if Exists then begin
    { Native enumeration distinguishes "empty" from access/enumeration errors. }
    if not GuardDirectoryContents(Path, True) then Exit;
  end;
  if not GuardCanonicalDirectory(Path, Rechecked, StillExists) then Exit;
  Result := (Exists = StillExists) and (CompareText(Canonical, Rechecked) = 0);
end;

function BkInstallDirectoryAllowed(const Path: String): Boolean;
var
  Roots: TStringList;
  OwnDir: String;
begin
  Result := False;
  Roots := TStringList.Create;
  try
    try
      if GuardCollectInstalled(Roots, OwnDir) then
        Result := GuardDestinationAllowed(Path, Roots, OwnDir);
    except
      { An unreadable registration, directory or MSI cache is not permission
        to overwrite it. Do not expose installation paths in diagnostics. }
      Result := False;
    end;
  finally
    Roots.Free;
  end;
end;
