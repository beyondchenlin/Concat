; Concat's Windows installer.
;
; Built by build-app.yml with Inno Setup from the staged folder the .msi
; is also made of, so the two ship the same files; this is the one a
; person double-clicks, and it puts Concat in the Start menu and can take
; it out again. Everything it needs is handed in on the command line:
;
;   iscc /DVersion=0.2.15 /DArch=x64compatible /DSuffix=x86_64 ^
;        /DStage=C:\...\stage\Concat-0.2.15-windows-x86_64 /DOut=C:\...\stage ^
;        assets\windows\concat.iss
;
; Arch is Inno's own word for the machine: x64compatible for the x86_64
; build (which also installs on ARM PCs, under emulation), arm64 for the
; native one. Suffix is the bundle's word for it, which names the file.

#ifndef Version
  #error Version is required
#endif
#ifndef Arch
  #error Arch is required: x64compatible or arm64
#endif
#ifndef Suffix
  #error Suffix is required: x86_64 or aarch64
#endif
#ifndef Stage
  #error Stage is required: the staged folder to install
#endif
#ifndef Out
  #define Out "."
#endif

[Setup]
; Uninstall removes installed program files only. Model/cache/log/profile data
; remain under the original user-owned directories; do not recursively delete
; another product profile or follow user-controlled directory redirections.
; The existing BK product identity is preserved from the installed 0.2.12
; release. The upstream Concat install has its own identity and is untouched.
AppId={{A8DCE4CA-3E70-4263-9ED8-319D23851DC4}
AppName=BK CUT
AppVersion={#Version}
AppVerName=BK CUT {#Version}
AppPublisher=Concat contributors
AppPublisherURL=https://github.com/beyondchenlin/Concat
AppSupportURL=https://github.com/beyondchenlin/Concat/issues
AppUpdatesURL=https://github.com/beyondchenlin/Concat/releases
DefaultDirName={localappdata}\Programs\BK CUT
DefaultGroupName=BK CUT
UsePreviousAppDir=yes
CloseApplications=no
RestartApplications=no
DisableProgramGroupPage=yes
LicenseFile=..\..\LICENSE
OutputDir={#Out}
OutputBaseFilename=BK CUT-{#Version}-windows-{#Suffix}-setup
SetupIconFile=..\icons\bk-cut-app.ico
WizardSmallImageFile=..\brand\bk-cut-full-256.png
ChangesAssociations=yes
UninstallDisplayIcon={app}\bk-cut-app.ico
UninstallDisplayName=BK CUT
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed={#Arch}
ArchitecturesInstallIn64BitMode={#Arch}
; For the user alone unless they ask for the machine: no prompt for an
; administrator to install a video editor into one's own account.
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog
; Follow Windows' display language when the setup speaks it, and ask only
; when it does not.
ShowLanguageDialog=auto

[Languages]
; Every language the app ships. Inno Setup carries the official
; translations. The ones it keeps as unofficial - Chinese, Persian,
; Croatian, Bengali, Hindi, Indonesian, Urdu, Vietnamese - and the ones
; made official lately - Korean, Arabic and Thai, which an older compiler
; lacks - are vendored in languages/ from the Inno Setup 6.7.1 tree
; (https://github.com/jrsoftware/issrc/tree/is-6_7_1/Files/Languages),
; verbatim, so the setup offers them whatever the compiler on the build
; machine ships (#277). Some are in an older format, which the compiler
; still reads with the newer messages in English and a warning for each:
; Traditional Chinese 6.1, Urdu 6.1, Indonesian 6.4, and Bengali and Hindi
; 5.5.3, whose obsolete title and copyright font sizes it ignores.
Name: "english"; MessagesFile: "compiler:Default.isl"
Name: "german"; MessagesFile: "compiler:Languages\German.isl"
Name: "spanish"; MessagesFile: "compiler:Languages\Spanish.isl"
Name: "french"; MessagesFile: "compiler:Languages\French.isl"
Name: "italian"; MessagesFile: "compiler:Languages\Italian.isl"
Name: "japanese"; MessagesFile: "compiler:Languages\Japanese.isl"
Name: "brazilianportuguese"; MessagesFile: "compiler:Languages\BrazilianPortuguese.isl"
Name: "russian"; MessagesFile: "compiler:Languages\Russian.isl"
Name: "turkish"; MessagesFile: "compiler:Languages\Turkish.isl"
Name: "chinesesimplified"; MessagesFile: "languages\ChineseSimplified.isl"
Name: "chinesetraditional"; MessagesFile: "languages\ChineseTraditional.isl"
Name: "korean"; MessagesFile: "languages\Korean.isl"
Name: "croatian"; MessagesFile: "languages\Croatian.isl"
Name: "hungarian"; MessagesFile: "compiler:Languages\Hungarian.isl"
Name: "farsi"; MessagesFile: "languages\Farsi.isl"
Name: "dutch"; MessagesFile: "compiler:Languages\Dutch.isl"
Name: "hebrew"; MessagesFile: "compiler:Languages\Hebrew.isl"
Name: "polish"; MessagesFile: "compiler:Languages\Polish.isl"
Name: "ukrainian"; MessagesFile: "compiler:Languages\Ukrainian.isl"
Name: "arabic"; MessagesFile: "languages\Arabic.isl"
Name: "thai"; MessagesFile: "languages\Thai.isl"
Name: "bengali"; MessagesFile: "languages\Bengali.islu"
Name: "hindi"; MessagesFile: "languages\Hindi.islu"
Name: "indonesian"; MessagesFile: "languages\Indonesian.isl"
Name: "urdu"; MessagesFile: "languages\Urdu.isl"
Name: "vietnamese"; MessagesFile: "languages\Vietnamese.isl"

[CustomMessages]
english.SafeGraphics=safe graphics
german.SafeGraphics=sichere Grafik
spanish.SafeGraphics=gráficos seguros
french.SafeGraphics=mode graphique sans échec
italian.SafeGraphics=grafica sicura
japanese.SafeGraphics=セーフグラフィックス
brazilianportuguese.SafeGraphics=gráficos seguros
russian.SafeGraphics=безопасная графика
turkish.SafeGraphics=güvenli grafik
chinesesimplified.SafeGraphics=安全图形模式
chinesetraditional.SafeGraphics=安全圖形模式
korean.SafeGraphics=안전 그래픽
croatian.SafeGraphics=sigurna grafika
farsi.SafeGraphics=گرافیک ایمن
dutch.SafeGraphics=veilige grafische modus
hebrew.SafeGraphics=מצב גרפי בטוח
polish.SafeGraphics=bezpieczna grafika
ukrainian.SafeGraphics=безпечна графіка
arabic.SafeGraphics=وضع الرسومات الآمن
thai.SafeGraphics=โหมดกราฟิกปลอดภัย
bengali.SafeGraphics=নিরাপদ গ্রাফিক্স
hindi.SafeGraphics=सुरक्षित ग्राफ़िक्स
indonesian.SafeGraphics=grafis aman
urdu.SafeGraphics=محفوظ گرافکس
vietnamese.SafeGraphics=đồ họa an toàn

english.UnsafeInstallFolder=This folder cannot be used safely. Choose an empty folder for a new installation, or the existing BK CUT installation folder for an upgrade. Concat installation folders and their parent/subfolders cannot be used. Existing installations have not been changed.
german.UnsafeInstallFolder=Dieser Ordner kann nicht sicher verwendet werden. Wählen Sie für eine Neuinstallation einen leeren Ordner oder für ein Upgrade den vorhandenen BK CUT-Installationsordner. Concat-Installationsordner sowie deren über- und untergeordnete Ordner sind nicht zulässig. Vorhandene Installationen wurden nicht verändert.
spanish.UnsafeInstallFolder=Esta carpeta no se puede utilizar de forma segura. Elija una carpeta vacía para una instalación nueva o la carpeta existente de BK CUT para actualizar. No se permiten las carpetas de Concat ni sus carpetas superiores o inferiores. No se han modificado las instalaciones existentes.
french.UnsafeInstallFolder=Ce dossier ne peut pas être utilisé en toute sécurité. Choisissez un dossier vide pour une nouvelle installation ou le dossier existant de BK CUT pour une mise à niveau. Les dossiers de Concat, leurs dossiers parents et leurs sous-dossiers sont interdits. Les installations existantes n’ont pas été modifiées.
italian.UnsafeInstallFolder=Questa cartella non può essere usata in sicurezza. Scegli una cartella vuota per una nuova installazione o la cartella esistente di BK CUT per un aggiornamento. Le cartelle di Concat, le cartelle superiori e le sottocartelle non sono consentite. Le installazioni esistenti non sono state modificate.
japanese.UnsafeInstallFolder=このフォルダーは安全に使用できません。新規インストールには空のフォルダーを、更新には既存の BK CUT インストール先を選んでください。Concat のインストール先と、その親フォルダー・サブフォルダーは使用できません。既存のインストールは変更されていません。
brazilianportuguese.UnsafeInstallFolder=Esta pasta não pode ser usada com segurança. Escolha uma pasta vazia para uma nova instalação ou a pasta existente do BK CUT para atualizar. Pastas de instalação do Concat e suas pastas superiores ou subpastas não são permitidas. As instalações existentes não foram alteradas.
russian.UnsafeInstallFolder=Эту папку нельзя безопасно использовать. Для новой установки выберите пустую папку, а для обновления — существующую папку BK CUT. Папки Concat, их родительские папки и подпапки не допускаются. Существующие установки не изменены.
turkish.UnsafeInstallFolder=Bu klasör güvenle kullanılamaz. Yeni kurulum için boş bir klasör, yükseltme için mevcut BK CUT kurulum klasörünü seçin. Concat kurulum klasörleri ile bunların üst ve alt klasörleri kullanılamaz. Mevcut kurulumlar değiştirilmedi.
chinesesimplified.UnsafeInstallFolder=此文件夹无法安全用于安装。新装请选择空文件夹，升级请选择已有的 BK CUT 安装文件夹。不得选择 Concat 的安装文件夹及其上级或子文件夹。现有安装未被改动。
chinesetraditional.UnsafeInstallFolder=此資料夾無法安全用於安裝。新安裝請選擇空資料夾，升級請選擇現有的 BK CUT 安裝資料夾。不得選擇 Concat 的安裝資料夾及其上層或子資料夾。現有安裝未被更動。
korean.UnsafeInstallFolder=이 폴더는 안전하게 사용할 수 없습니다. 새 설치에는 빈 폴더를, 업그레이드에는 기존 BK CUT 설치 폴더를 선택하세요. Concat 설치 폴더와 그 상위 및 하위 폴더는 사용할 수 없습니다. 기존 설치는 변경되지 않았습니다.
croatian.UnsafeInstallFolder=Ova se mapa ne može sigurno koristiti. Za novu instalaciju odaberite praznu mapu, a za nadogradnju postojeću instalacijsku mapu BK CUT. Instalacijske mape programa Concat te njihove nadređene i podređene mape nisu dopuštene. Postojeće instalacije nisu promijenjene.
hungarian.UnsafeInstallFolder=Ez a mappa nem használható biztonságosan. Új telepítéshez válasszon üres mappát, frissítéshez pedig a BK CUT meglévő telepítési mappáját. A Concat telepítési mappái, valamint azok szülő- és almappái nem használhatók. A meglévő telepítések nem változtak.
farsi.UnsafeInstallFolder=استفاده از این پوشه برای نصب ایمن نیست. برای نصب جدید یک پوشه خالی و برای ارتقا پوشه نصب فعلی BK CUT را انتخاب کنید. پوشه نصب Concat و پوشه‌های بالادست یا زیرپوشه‌های آن قابل استفاده نیستند. نصب‌های موجود تغییر نکرده‌اند.
dutch.UnsafeInstallFolder=Deze map kan niet veilig worden gebruikt. Kies voor een nieuwe installatie een lege map of voor een upgrade de bestaande installatiemap van BK CUT. Installatiemappen van Concat en hun bovenliggende mappen en submappen zijn niet toegestaan. Bestaande installaties zijn niet gewijzigd.
hebrew.UnsafeInstallFolder=לא ניתן להשתמש בתיקייה זו בבטחה. להתקנה חדשה יש לבחור תיקייה ריקה, ולשדרוג יש לבחור את תיקיית ההתקנה הקיימת של BK CUT. אין להשתמש בתיקיות ההתקנה של Concat, בתיקיות האב שלהן או בתיקיות המשנה שלהן. ההתקנות הקיימות לא שונו.
polish.UnsafeInstallFolder=Nie można bezpiecznie użyć tego folderu. Dla nowej instalacji wybierz pusty folder, a dla aktualizacji istniejący folder instalacyjny BK CUT. Foldery instalacyjne Concat oraz ich foldery nadrzędne i podfoldery są niedozwolone. Istniejące instalacje nie zostały zmienione.
ukrainian.UnsafeInstallFolder=Цю папку не можна безпечно використати. Для нової інсталяції виберіть порожню папку, а для оновлення — наявну папку BK CUT. Папки Concat, їхні батьківські папки та підпапки не допускаються. Наявні інсталяції не змінено.
arabic.UnsafeInstallFolder=لا يمكن استخدام هذا المجلد بأمان. اختر مجلدًا فارغًا للتثبيت الجديد، أو مجلد تثبيت BK CUT الحالي للترقية. لا يجوز استخدام مجلدات تثبيت Concat أو المجلدات الأصلية أو الفرعية لها. لم يتم تغيير التثبيتات الحالية.
thai.UnsafeInstallFolder=ไม่สามารถใช้โฟลเดอร์นี้ได้อย่างปลอดภัย สำหรับการติดตั้งใหม่ให้เลือกโฟลเดอร์ว่าง สำหรับการอัปเกรดให้เลือกโฟลเดอร์ติดตั้ง BK CUT เดิม ห้ามใช้โฟลเดอร์ติดตั้ง Concat รวมถึงโฟลเดอร์แม่และโฟลเดอร์ย่อยของโฟลเดอร์นั้น การติดตั้งเดิมยังไม่ถูกเปลี่ยนแปลง
bengali.UnsafeInstallFolder=এই ফোল্ডারটি নিরাপদে ব্যবহার করা যাবে না। নতুন ইনস্টলেশনের জন্য একটি খালি ফোল্ডার বা আপগ্রেডের জন্য BK CUT-এর বিদ্যমান ইনস্টলেশন ফোল্ডার বেছে নিন। Concat-এর ইনস্টলেশন ফোল্ডার এবং তার মূল বা উপফোল্ডার ব্যবহার করা যাবে না। বিদ্যমান ইনস্টলেশন পরিবর্তন করা হয়নি।
hindi.UnsafeInstallFolder=इस फ़ोल्डर का सुरक्षित रूप से उपयोग नहीं किया जा सकता। नई स्थापना के लिए खाली फ़ोल्डर या अपग्रेड के लिए BK CUT का मौजूदा स्थापना फ़ोल्डर चुनें। Concat के स्थापना फ़ोल्डर और उनके मूल या उपफ़ोल्डर का उपयोग नहीं किया जा सकता। मौजूदा स्थापनाओं में कोई बदलाव नहीं किया गया है।
indonesian.UnsafeInstallFolder=Folder ini tidak dapat digunakan dengan aman. Pilih folder kosong untuk instalasi baru, atau folder instalasi BK CUT yang ada untuk peningkatan. Folder instalasi Concat serta folder induk dan subfoldernya tidak boleh digunakan. Instalasi yang ada belum diubah.
urdu.UnsafeInstallFolder=اس فولڈر کو محفوظ طریقے سے استعمال نہیں کیا جا سکتا۔ نئی تنصیب کے لیے خالی فولڈر یا اپ گریڈ کے لیے BK CUT کا موجودہ تنصیبی فولڈر منتخب کریں۔ Concat کے تنصیبی فولڈر، ان کے بالائی فولڈر اور ذیلی فولڈر استعمال نہیں کیے جا سکتے۔ موجودہ تنصیبات میں کوئی تبدیلی نہیں کی گئی۔
vietnamese.UnsafeInstallFolder=Không thể sử dụng thư mục này một cách an toàn. Chọn thư mục trống để cài đặt mới hoặc thư mục cài đặt BK CUT hiện có để nâng cấp. Không được dùng thư mục cài đặt Concat, thư mục cha hoặc thư mục con của nó. Các bản cài đặt hiện có chưa bị thay đổi.

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"; Flags: unchecked

[Files]
Source: "{#Stage}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "..\icons\bk-cut-app.ico"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{autoprograms}\BK CUT"; Filename: "{app}\concat.exe"; IconFilename: "{app}\bk-cut-app.ico"
; The way in when a graphics driver draws the window as coloured squares:
; it turns off Settings > General > Draw on the GPU, which that window hides.
Name: "{autoprograms}\BK CUT ({cm:SafeGraphics})"; Filename: "{app}\concat.exe"; Parameters: "--software"; IconFilename: "{app}\bk-cut-app.ico"
Name: "{autodesktop}\BK CUT"; Filename: "{app}\concat.exe"; IconFilename: "{app}\bk-cut-app.ico"; Check: WantsBkDesktopShortcut

[InstallDelete]
; Only the known previous BK product shortcuts are retired. User projects,
; settings, credentials and the separately installed upstream app are retained.
Type: files; Name: "{autoprograms}\BK CAT.lnk"; Check: IsBkProductUpgrade
Type: files; Name: "{autoprograms}\BK CAT (safe graphics).lnk"; Check: IsBkProductUpgrade
Type: files; Name: "{autodesktop}\BK CAT.lnk"; Check: IsBkProductUpgrade

[Code]
#include "install-directory-guard.iss"

var
  PreserveBkDesktopShortcut: Boolean;

function IsBkProductUpgrade: Boolean;
begin
  Result := RegKeyExists(HKCU, 'Software\Microsoft\Windows\CurrentVersion\Uninstall\{A8DCE4CA-3E70-4263-9ED8-319D23851DC4}_is1') or
    RegKeyExists(HKLM, 'Software\Microsoft\Windows\CurrentVersion\Uninstall\{A8DCE4CA-3E70-4263-9ED8-319D23851DC4}_is1');
end;

procedure InitializeWizard;
begin
  PreserveBkDesktopShortcut := IsBkProductUpgrade and
    (FileExists(ExpandConstant('{autodesktop}\BK CUT.lnk')) or
     FileExists(ExpandConstant('{autodesktop}\BK CAT.lnk')));
end;

function WantsBkDesktopShortcut: Boolean;
begin
  Result := WizardIsTaskSelected('desktopicon') or PreserveBkDesktopShortcut;
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  Result := '';
  if not BkInstallDirectoryAllowed(WizardDirValue) then
    Result := CustomMessage('UnsafeInstallFolder');
end;

[Run]
Filename: "{app}\concat.exe"; Description: "{cm:LaunchProgram,BK CUT}"; Flags: nowait postinstall skipifsilent
