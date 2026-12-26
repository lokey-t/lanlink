use super::Result;
use windows::{
    core::{s, Interface, PCSTR},
    Win32::{
        Foundation::HMODULE,
        Graphics::{
            Direct3D::{
                Fxc::D3DCompile, D3D_DRIVER_TYPE_HARDWARE, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST,
            },
            Direct3D11::*,
            Dxgi::{Common::*, *},
        },
    },
};

pub struct Gpu {
    pub device: ID3D11Device,
    pub target: ID3D11Texture2D,
    context: ID3D11DeviceContext,
    capture: Option<IDXGIOutputDuplication>,
    source: ID3D11Texture2D,
    constants: ID3D11Buffer,
    params: [f32; 8],
    shape: u32,
    visible: bool,
    hotspot: (i32, i32),
    pub separate_cursor: bool,
    pub present_us: u32,
    pub changed: bool,
    ready: bool,
    viewport: (u32, u32),
}

unsafe fn shader(entry: PCSTR, profile: PCSTR) -> Result<Vec<u8>> {
    let src = include_bytes!("frame.hlsl");
    let (mut code, mut log) = (None, None);
    if let Err(e) = D3DCompile(
        src.as_ptr().cast(),
        src.len(),
        PCSTR::null(),
        None,
        None,
        entry,
        profile,
        0,
        0,
        &mut code,
        Some(&mut log),
    ) {
        if let Some(log) = log {
            let bytes =
                std::slice::from_raw_parts(log.GetBufferPointer().cast(), log.GetBufferSize());
            return Err(String::from_utf8_lossy(bytes).into_owned().into());
        }
        return Err(e.into());
    }
    let code = code.unwrap();
    Ok(std::slice::from_raw_parts(code.GetBufferPointer().cast(), code.GetBufferSize()).to_vec())
}

unsafe fn texture(
    device: &ID3D11Device,
    w: u32,
    h: u32,
    bind: D3D11_BIND_FLAG,
) -> Result<ID3D11Texture2D> {
    let mut tex = None;
    device.CreateTexture2D(
        &D3D11_TEXTURE2D_DESC {
            Width: w,
            Height: h,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC {
                Count: 1,
                Quality: 0,
            },
            BindFlags: bind.0 as u32,
            ..Default::default()
        },
        None,
        Some(&mut tex),
    )?;
    Ok(tex.unwrap())
}

#[link(name = "kernel32")]
extern "system" {
    fn QueryPerformanceCounter(value: *mut i64) -> i32;
    fn QueryPerformanceFrequency(value: *mut i64) -> i32;
}

impl Gpu {
    pub unsafe fn new(test: bool, sw: u32, sh: u32, w: u32, h: u32) -> Result<Self> {
        let (mut device, mut context) = (None, None);
        D3D11CreateDevice(
            None,
            D3D_DRIVER_TYPE_HARDWARE,
            HMODULE::default(),
            D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            None,
            D3D11_SDK_VERSION,
            Some(&mut device),
            None,
            Some(&mut context),
        )?;
        let (device, context) = (device.unwrap(), context.unwrap());
        let capture = if test {
            None
        } else {
            let adapter = device.cast::<IDXGIDevice>()?.GetAdapter()?;
            let output = adapter.EnumOutputs(0)?.cast::<IDXGIOutput1>()?;
            let dup = output.DuplicateOutput(&device)?;
            let desc = dup.GetDesc();
            if desc.Rotation != DXGI_MODE_ROTATION_IDENTITY
                || desc.ModeDesc.Width != sw
                || desc.ModeDesc.Height != sh
            {
                return Err("DXGI primary display changed".into());
            }
            Some(dup)
        };
        let source = texture(&device, sw, sh, D3D11_BIND_SHADER_RESOURCE)?;
        let target = texture(&device, w, h, D3D11_BIND_RENDER_TARGET)?;
        let (mut view, mut output) = (None, None);
        device.CreateShaderResourceView(&source, None, Some(&mut view))?;
        device.CreateRenderTargetView(&target, None, Some(&mut output))?;
        let (mut vs, mut ps, mut constants, mut sampler) = (None, None, None, None);
        device.CreateVertexShader(&shader(s!("vertex"), s!("vs_5_0"))?, None, Some(&mut vs))?;
        let entry = if test { s!("synthetic") } else { s!("desktop") };
        device.CreatePixelShader(&shader(entry, s!("ps_5_0"))?, None, Some(&mut ps))?;
        device.CreateBuffer(
            &D3D11_BUFFER_DESC {
                ByteWidth: 32,
                BindFlags: D3D11_BIND_CONSTANT_BUFFER.0 as u32,
                ..Default::default()
            },
            None,
            Some(&mut constants),
        )?;
        device.CreateSamplerState(
            &D3D11_SAMPLER_DESC {
                Filter: D3D11_FILTER_MIN_MAG_MIP_LINEAR,
                AddressU: D3D11_TEXTURE_ADDRESS_CLAMP,
                AddressV: D3D11_TEXTURE_ADDRESS_CLAMP,
                AddressW: D3D11_TEXTURE_ADDRESS_CLAMP,
                ComparisonFunc: D3D11_COMPARISON_NEVER,
                MaxAnisotropy: 1,
                ..Default::default()
            },
            Some(&mut sampler),
        )?;
        context.IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
        context.VSSetShader(vs.as_ref(), None);
        context.PSSetShader(ps.as_ref(), None);
        context.PSSetConstantBuffers(0, Some(&[constants.clone()]));
        context.PSSetSamplers(0, Some(&[sampler]));
        context.PSSetShaderResources(0, Some(&[view]));
        context.OMSetRenderTargets(Some(&[output]), None);
        Ok(Self {
            device,
            context,
            target,
            source,
            capture,
            constants: constants.unwrap(),
            params: [sw as f32, sh as f32, 0., 0., 0., 0., 0., 0.],
            shape: 0,
            visible: false,
            hotspot: (0, 0),
            separate_cursor: false,
            present_us: 0,
            changed: false,
            ready: test,
            viewport: (0, 0),
        })
    }

    unsafe fn pointer(&mut self, dup: &IDXGIOutputDuplication, bytes: u32) -> Result<()> {
        if bytes > 4 * 1024 * 1024 {
            return Err("oversized cursor".into());
        }
        let mut data = vec![0u8; bytes as usize];
        let mut info = DXGI_OUTDUPL_POINTER_SHAPE_INFO::default();
        let mut size = 0;
        dup.GetFramePointerShape(bytes, data.as_mut_ptr().cast(), &mut size, &mut info)?;
        let (w, mut h, mut pitch) = (info.Width, info.Height, info.Pitch);
        if w == 0
            || w > 1024
            || h == 0
            || h > 2048
            || u64::from(pitch) * u64::from(h) > bytes as u64
        {
            return Err("invalid cursor size".into());
        }
        if info.Type == DXGI_OUTDUPL_POINTER_SHAPE_TYPE_MONOCHROME.0 as u32 {
            if pitch * 8 < w || h % 2 != 0 {
                return Err("invalid pointer mask".into());
            }
            h /= 2;
            data = expand_masks(&data, w, h, pitch);
            pitch = w * 4;
        } else if pitch < w * 4 {
            return Err("invalid cursor pitch".into());
        }
        let tex = texture(&self.device, w, h, D3D11_BIND_SHADER_RESOURCE)?;
        self.context
            .UpdateSubresource(&tex, 0, None, data.as_ptr().cast(), pitch, 0);
        let mut view = None;
        self.device
            .CreateShaderResourceView(&tex, None, Some(&mut view))?;
        self.context.PSSetShaderResources(1, Some(&[view]));
        self.params[4] = w as f32;
        self.params[5] = h as f32;
        self.hotspot = (info.HotSpot.x, info.HotSpot.y);
        self.shape = info.Type;
        Ok(())
    }

    pub fn cursor(&self) -> Option<(u16, u16)> {
        if !self.separate_cursor || !self.visible || self.shape == 0 { return None; }
        let x = self.params[2] as i32 + self.hotspot.0;
        let y = self.params[3] as i32 + self.hotspot.1;
        Some((x.clamp(0, self.params[0] as i32 - 1) as u16,
              y.clamp(0, self.params[1] as i32 - 1) as u16))
    }

    pub unsafe fn draw(&mut self, index: u32, size: (u32, u32), wait_ms: u32) -> Result<bool> {
        self.present_us = 0;
        self.changed = true;
        let resized = self.viewport != size;
        if resized {
            self.context.RSSetViewports(Some(&[D3D11_VIEWPORT {
                Width: size.0 as f32,
                Height: size.1 as f32,
                MaxDepth: 1.,
                ..Default::default()
            }]));
            self.viewport = size;
        }
        if let Some(dup) = self.capture.clone() {
            let mut frame = None;
            let mut info = DXGI_OUTDUPL_FRAME_INFO::default();
            match dup.AcquireNextFrame(wait_ms, &mut info, &mut frame) {
                // Reuse the last rendered texture for static displays, including IDRs.
                Err(e) if e.code() == DXGI_ERROR_WAIT_TIMEOUT => {
                    self.changed = resized;
                    if resized && self.ready {
                        self.render(index);
                    }
                    return Ok(self.ready);
                }
                Err(e) => return Err(e.into()),
                Ok(()) => {}
            }
            let copy = (|| -> Result<()> {
                if info.LastPresentTime > 0 {
                    let mut ticks = 0;
                    let mut freq = 0;
                    if QueryPerformanceCounter(&mut ticks) != 0 && QueryPerformanceFrequency(&mut freq) != 0 && freq > 0 {
                        self.present_us = ((ticks - info.LastPresentTime).clamp(0, freq) * 1_000_000 / freq) as u32;
                    }
                }
                let desktop = frame.unwrap().cast::<ID3D11Texture2D>()?;
                if info.LastPresentTime != 0 || !self.ready {
                    self.context.CopyResource(&self.source, &desktop);
                }
                if info.LastMouseUpdateTime != 0 {
                    self.visible = info.PointerPosition.Visible.as_bool();
                    self.params[2] = info.PointerPosition.Position.x as f32;
                    self.params[3] = info.PointerPosition.Position.y as f32;
                }
                if info.PointerShapeBufferSize > 0 {
                    self.pointer(&dup, info.PointerShapeBufferSize)?;
                }
                Ok(())
            })();
            dup.ReleaseFrame()?;
            copy?;
        }
        self.render(index);
        self.ready = true;
        Ok(true)
    }
    unsafe fn render(&mut self, index: u32) {
        self.params[6] = if self.visible && self.cursor().is_none() { self.shape as f32 } else { 0. };
        self.params[7] = index as f32;
        self.context
            .UpdateSubresource(&self.constants, 0, None, self.params.as_ptr().cast(), 0, 0);
        self.context.Draw(3, 0);
    }
}

// Two stacked 1-bit masks, MSB first. The shader evaluates (screen AND red) XOR green.
fn expand_masks(data: &[u8], w: u32, h: u32, pitch: u32) -> Vec<u8> {
    let mut dst = Vec::with_capacity((w * h * 4) as usize);
    for y in 0..h {
        for x in 0..w {
            let bit = |row| {
                if data[(row * pitch + x / 8) as usize] & (128 >> (x % 8)) != 0 {
                    255
                } else {
                    0
                }
            };
            dst.extend_from_slice(&[0, bit(y + h), bit(y), 255]);
        }
    }
    dst
}

#[test]
fn compile_desktop_shader_without_capturing() {
    unsafe {
        shader(s!("desktop"), s!("ps_5_0")).unwrap();
    }
}

#[test]
#[ignore = "requires a D3D11 hardware device"]
fn scale_bgra_and_composite_cursor_offscreen() -> Result<()> {
    unsafe {
        // No DuplicateOutput. Feed a known texture to the actual desktop shader.
        let mut gpu = Gpu::new(true, 64, 32, 32, 16)?;
        let mut ps = None;
        gpu.device
            .CreatePixelShader(&shader(s!("desktop"), s!("ps_5_0"))?, None, Some(&mut ps))?;
        gpu.context.PSSetShader(ps.as_ref(), None);
        let bg = [0xff123456u32; 64 * 32];
        gpu.context
            .UpdateSubresource(&gpu.source, 0, None, bg.as_ptr().cast(), 64 * 4, 0);
        let cursor = texture(&gpu.device, 4, 4, D3D11_BIND_SHADER_RESOURCE)?;
        let color = [0xff224488u32; 16];
        gpu.context
            .UpdateSubresource(&cursor, 0, None, color.as_ptr().cast(), 16, 0);
        let mut view = None;
        gpu.device
            .CreateShaderResourceView(&cursor, None, Some(&mut view))?;
        gpu.context.PSSetShaderResources(1, Some(&[view]));
        gpu.params[4] = 4.;
        gpu.params[5] = 4.;
        gpu.visible = true;
        gpu.shape = DXGI_OUTDUPL_POINTER_SHAPE_TYPE_COLOR.0 as u32;
        gpu.draw(0, (32, 16), 0)?;
        let mut desc = D3D11_TEXTURE2D_DESC::default();
        gpu.target.GetDesc(&mut desc);
        desc.Usage = D3D11_USAGE_STAGING;
        desc.BindFlags = 0;
        desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ.0 as u32;
        let mut read = None;
        gpu.device.CreateTexture2D(&desc, None, Some(&mut read))?;
        let read = read.unwrap();
        gpu.context.CopyResource(&read, &gpu.target);
        let mut map = D3D11_MAPPED_SUBRESOURCE::default();
        gpu.context
            .Map(&read, 0, D3D11_MAP_READ, 0, Some(&mut map))?;
        let row = std::slice::from_raw_parts(map.pData.cast::<u32>(), 32);
        assert_eq!(&row[..3], &[color[0], color[0], bg[0]]);
        gpu.context.Unmap(&read, 0);
    }
    Ok(())
}

#[test]
fn monochrome_cursor_with_pitch_padding() {
    assert_eq!(
        expand_masks(&[0x90, 0, 0x50, 0], 4, 1, 2),
        [0, 0, 255, 255, 0, 255, 0, 255, 0, 0, 0, 255, 0, 255, 255, 255]
    );
}
