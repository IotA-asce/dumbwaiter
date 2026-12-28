import CoreImage
import Foundation
let a = CommandLine.arguments
let f = CIFilter(name: "CIQRCodeGenerator")!
f.setValue(a[1].data(using: .utf8), forKey: "inputMessage"); f.setValue("M", forKey: "inputCorrectionLevel")
let i = f.outputImage!.transformed(by: CGAffineTransform(scaleX: 16, y: 16))
let bg = CIImage(color: .white).cropped(to: i.extent.insetBy(dx: -48, dy: -48))
try CIContext().writePNGRepresentation(of: i.composited(over: bg), to: URL(fileURLWithPath: a[2]), format: .RGBA8, colorSpace: CGColorSpace(name: CGColorSpace.sRGB)!)
