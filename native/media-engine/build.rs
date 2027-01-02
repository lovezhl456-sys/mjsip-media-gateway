use std::{env, fs, path::PathBuf, process::Command};

// 锁定版本的 VAD 源码末尾声明的是宿主集成测试，依赖宿主的事件和音轨系统。
// 只在 Cargo 输出目录分离该声明。生产代码、权重、源文件和宿主自己的测试均保持原样。
fn main() {
    println!("cargo:rerun-if-env-changed=TINY_VAD_DIR");
    println!("cargo:rerun-if-changed=vad.sha256");
    let source = PathBuf::from(env::var_os("TINY_VAD_DIR").expect("请设置 TINY_VAD_DIR"));
    let out = PathBuf::from(env::var_os("OUT_DIR").unwrap());
    let manifest = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("vad.sha256");
    for line in include_str!("vad.sha256").lines() {
        let file = line.split_whitespace().nth(1).unwrap();
        println!("cargo:rerun-if-changed={}", source.join(file).display());
    }
    let checked = Command::new("shasum")
        .args(["-a", "256", "-c"])
        .arg(manifest)
        .current_dir(&source)
        .status()
        .expect("无法核对 VAD 源文件");
    assert!(checked.success(), "TinySilero 版本不匹配");
    let code = fs::read_to_string(source.join("tiny_silero.rs")).unwrap();
    let core = code
        .trim_end()
        .strip_suffix("#[cfg(test)]\nmod tests;")
        .expect("上游测试边界已变化，更新适配前请重新核对");
    fs::write(out.join("tiny_silero.rs"), core).unwrap();
    fs::copy(
        source.join("silero_weights.bin"),
        out.join("silero_weights.bin"),
    )
    .unwrap();
}
