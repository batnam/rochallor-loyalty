(module
  (func (export "classify") (param $mcc i32) (result i32)
    local.get $mcc
    i32.const 100
    i32.div_u
    i32.const 54
    i32.eq))
