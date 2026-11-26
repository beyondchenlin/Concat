// SPDX-License-Identifier: AGPL-3.0-or-later
//! Feature-gated executable for isolated native, platform and document checks.

fn main() {
    concat_host::crash::catch();
    let args: Vec<_> = std::env::args().skip(1).collect();
    // Every child uses the candidate's own real worker entry points.
    // Refuse an unmarked data root before any codec/worker starts.
    if args
        .first()
        .is_some_and(|arg| arg == concat_worker::FLAG || arg == concat_media::encode::apart::FLAG)
    {
        if let Err(error) = concat_host::AppDirs::locate() {
            eprintln!("isolated worker data root refused: {error}");
            std::process::exit(1);
        }
        match args.as_slice() {
            [flag, job] if flag == concat_worker::FLAG => {
                let _ = concat_host::logs::open_console(None);
                let table = [
                    concat_worker::entry::<concat_host::export_apart::Export>(),
                    concat_worker::entry::<concat_speech::apart::Transcribe>(),
                ];
                std::process::exit(concat_worker::serve(&table, job));
            }
            [flag] if flag == concat_media::encode::apart::FLAG => {
                concat_media::encode::apart::answer();
                return;
            }
            _ => std::process::exit(1),
        }
    }
    if let Ok(program) = std::env::current_exe() {
        concat_host::export_apart::serve_from(program);
    }
    let result = if args.windows(2).any(|pair| pair == ["--mode", "script"]) {
        concat::agent::script_probe::run()
    } else {
        concat::agent::probe::run()
    };
    if let Err(error) = result {
        eprintln!("isolated native integration failed: {error}");
        std::process::exit(1);
    }
}
