fn main() {
    tonic_build::compile_protos("proto/bench.proto").expect("compile benchmark proto");
}
